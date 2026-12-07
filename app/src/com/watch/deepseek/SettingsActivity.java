package com.watch.deepseek;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 设置（240x240 方屏）v1.7：二级菜单结构。
 * 主页 = 分类列表（每类一行，点进二级页）；左上角「← 返回」：二级页回主页，主页退出。
 * 分类：登录与账号 / 快捷按钮 / 拍照提问词 / 会话管理 / 悬浮球 / 关于。
 */
public class SettingsActivity extends Activity {

    private static final int PAGE_MAIN = 0, PAGE_LOGIN = 1, PAGE_QB = 2,
            PAGE_PP = 3, PAGE_SESS = 4, PAGE_ABOUT = 5;

    private int page = PAGE_MAIN;

    /** 当前页滚动容器（v1.9.1：字体调节 recreate 后恢复滚动位置用） */
    private ScrollView scroll;
    /** recreate() 前暂存的滚动位置（静态：重建后实例已换） */
    private static int resumeScrollY = 0;

    // ---- 登录页控件 ----
    private EditText tokenEdit;
    private TextView loginState, logoutBtn;
    // ---- 会话页控件 ----
    private LinearLayout sessionsBox;

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** v1.9.1：字体缩放辅助——所有文字大小经 sz() 乘以用户设置的比例 */
    private float fsc() { return ChatStore.getFontScale(this); }

    private void sz(TextView t, float base) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, base * fsc());
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ChatStore.applyOrientationLock(this);   // v1.8.2：方向锁定
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        showPage(PAGE_MAIN);
        if (resumeScrollY > 0) {   // v1.9.1：字体调节重建后回到原位置
            final int y = resumeScrollY;
            resumeScrollY = 0;
            scroll.post(new Runnable() {
                @Override public void run() { scroll.scrollTo(0, y); }
            });
        }
    }

    @Override public void onBackPressed() {
        if (page != PAGE_MAIN) showPage(PAGE_MAIN);
        else super.onBackPressed();
    }

    // ---------------------------------------------------------------- 页面框架

    /** 构建页面骨架：滚动容器 + 顶行（返回 + 标题），返回内容列 */
    private LinearLayout frame(String title, final Integer backTo) {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        scroll = sv;   // v1.9.1：记录当前页滚动容器
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(8), dp(14), dp(12));
        sv.addView(col, new LinearLayout.LayoutParams(-1, -2));
        setContentView(sv);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = bigBtn(backTo == null ? "× 退出" : "← 返回", 0x22FFFFFF, 0xFFE8EAF0, false);
        sz(back, 14);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (backTo == null) finish();
                else showPage(backTo);
            }
        });
        top.addView(back, new LinearLayout.LayoutParams(dp(84), dp(38)));

        TextView t = new TextView(this);
        t.setText("  " + title);
        t.setTextColor(0xFF4D6BFE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        sz(t, 15);
        top.addView(t, new LinearLayout.LayoutParams(-2, -2));
        col.addView(top, new LinearLayout.LayoutParams(-1, -2));
        return col;
    }

    private void showPage(int p) {
        page = p;
        switch (p) {
            case PAGE_MAIN: buildMain(); break;
            case PAGE_LOGIN: buildLogin(); break;
            case PAGE_QB: buildQB(); break;
            case PAGE_PP: buildPP(); break;
            case PAGE_SESS: buildSess(); break;
            case PAGE_ABOUT: buildAbout(); break;
        }
    }

    // ---------------------------------------------------------------- 主菜单

    private void buildMain() {
        LinearLayout col = frame("设置", null);

        menuRow(col, "账", "登录与账号", loginSubtitle(), PAGE_LOGIN);
        menuRow(col, "快", "快捷按钮（侧键连击）", qbSubtitle(), PAGE_QB);
        menuRow(col, "拍", "拍照提问词", ppSubtitle(), PAGE_PP);
        menuRow(col, "话", "会话管理", sessSubtitle(), PAGE_SESS);
        menuRowToggle(col, "锁", "屏幕方向锁定", orientSubtitle());
        menuRowBool(col, "思", "深度思考", R_ID_DEEP);
        menuRowBool(col, "搜", "智能搜索", R_ID_SEARCH);
        menuRowBool(col, "链", "显示思维链", R_ID_COT);
        menuRowToggle2(col, "门", "相机侧键快门", shutterSubtitle());
        fontRow(col);   // v1.9.1：界面字体大小调节
        menuRow(col, "i", "关于", "", PAGE_ABOUT);
    }

    /** v1.8.9：三个布尔开关行的内部 id */
    private static final int R_ID_DEEP = 1, R_ID_SEARCH = 2, R_ID_COT = 3;

    /** v1.8.9：按 id 读布尔偏好 */
    private boolean boolPref(int id) {
        if (id == R_ID_DEEP) return ChatStore.isDeepThink(this);
        if (id == R_ID_SEARCH) return ChatStore.isWebSearch(this);
        return ChatStore.isShowCoT(this);
    }

    /** v1.8.9：按 id 写布尔偏好 */
    private void setBoolPref(int id, boolean v) {
        if (id == R_ID_DEEP) ChatStore.setDeepThink(this, v);
        else if (id == R_ID_SEARCH) ChatStore.setWebSearch(this, v);
        else ChatStore.setShowCoT(this, v);
    }

    /** v1.8.9：按 id 生成副标题 */
    private String boolSubtitle(int id) {
        boolean on = boolPref(id);
        if (id == R_ID_DEEP) return on ? "已开启（回答更深入，更慢）" : "已关闭（点此开启）";
        if (id == R_ID_SEARCH) return on ? "已开启（可联网查资料）" : "已关闭（点此开启）";
        return on ? "回复中显示思考过程" : "隐藏思考过程（点此显示）";
    }

    /** v1.8.9：通用布尔开关行（点击切换并刷新） */
    private void menuRowBool(LinearLayout col, String icon, String title, final int id) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView(icon), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        t.setSingleLine();
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        TextView s = new TextView(this);
        s.setText(boolSubtitle(id));
        s.setTextColor(boolPref(id) ? 0xFF4D6BFE : 0xFF7A8090);
        sz(s, 10);
        s.setSingleLine();
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = dp(2);
        mid.addView(s, sl);

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nv = !boolPref(id);
                setBoolPref(id, nv);
                if (id == R_ID_COT && nv && !boolPref(R_ID_DEEP))
                    toast("提示：需同时开启深度思考才会有效果");
                // v1.9.1：就地刷新副标题，不再重建整页（修复滚动跳顶）
                s.setText(boolSubtitle(id));
                s.setTextColor(nv ? 0xFF4D6BFE : 0xFF7A8090);
            }
        });
        col.addView(row);
    }

    private String orientSubtitle() {
        return ChatStore.isOrientationLocked(this) ? "锁定正向（点此改为跟随）" : "跟随传感器（点此锁定）";
    }

    /** v1.9.0：菜单行图标——彩色圆片 + 白色单字（替代 emoji，240 屏上更清晰统一） */
    private TextView iconView(String ch) {
        TextView ic = new TextView(this);
        ic.setText(ch);
        sz(ic, 15);
        ic.setTypeface(Typeface.DEFAULT_BOLD);
        ic.setTextColor(0xFFFFFFFF);
        ic.setGravity(Gravity.CENTER);
        GradientDrawable ig = new GradientDrawable();
        ig.setColor(iconColor(ch));
        ig.setShape(GradientDrawable.OVAL);
        ic.setBackground(ig);
        return ic;
    }

    /** 图标底色：按字取色，深色系卡片上一眼可辨 */
    private int iconColor(String ch) {
        if ("账".equals(ch)) return 0xFF4D6BFE;   // 蓝
        if ("快".equals(ch)) return 0xFF6C5CE7;   // 紫
        if ("拍".equals(ch)) return 0xFF00A5C4;   // 青
        if ("话".equals(ch)) return 0xFF00806E;   // 绿
        if ("锁".equals(ch)) return 0xFF7E57C2;   // 深紫
        if ("门".equals(ch)) return 0xFFD84315;   // 橙红（快门醒目）
        if ("思".equals(ch)) return 0xFF3949AB;   // 靛蓝
        if ("搜".equals(ch)) return 0xFF1E7FA8;   // 湖蓝
        if ("链".equals(ch)) return 0xFF5E6C8A;   // 灰蓝
        if ("字".equals(ch)) return 0xFF2E7D32;   // 绿（字体）
        if ("i".equals(ch)) return 0xFF4A5568;    // 灰
        return 0xFF3A4150;
    }

    /** v1.8.8：相机侧键快门连击副标题 */
    private String shutterSubtitle() {
        return ChatStore.getCamShutterClicks(this) == 2
                ? "双击拍摄（点此改为单击）" : "单击拍摄（点此改为双击）";
    }

    /** 菜单行：点击即切换布尔项并刷新（无子页） */
    private void menuRowToggle(LinearLayout col, String icon, String title, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView(icon), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(0xFF7A8090);
        sz(s, 10);
        s.setSingleLine();
        s.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = dp(2);
        mid.addView(s, sl);

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nv = !ChatStore.isOrientationLocked(SettingsActivity.this);
                ChatStore.setOrientationLocked(SettingsActivity.this, nv);
                ChatStore.applyOrientationLock(SettingsActivity.this);
                // v1.9.1：就地刷新副标题，不再重建整页（修复滚动跳顶）
                s.setText(orientSubtitle());
                s.setTextColor(nv ? 0xFF4D6BFE : 0xFF7A8090);
                toast(nv ? "方向已锁定正向" : "方向跟随传感器");
            }
        });
        col.addView(row);
    }

    /** v1.8.8：相机侧键快门连击切换行（单击⇄双击，防误触用双击） */
    private void menuRowToggle2(LinearLayout col, String icon, String title, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView(icon), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(0xFF7A8090);
        sz(s, 10);
        s.setSingleLine();
        s.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = dp(2);
        mid.addView(s, sl);

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int nv = ChatStore.getCamShutterClicks(SettingsActivity.this) == 2 ? 1 : 2;
                ChatStore.setCamShutterClicks(SettingsActivity.this, nv);
                // v1.9.1：就地刷新副标题，不再重建整页（修复滚动跳顶）
                s.setText(shutterSubtitle());
                toast(nv == 2 ? "相机侧键改为双击拍摄" : "相机侧键改为单击拍摄");
            }
        });
        col.addView(row);
    }

    /** v1.9.1：界面字体大小调节行——「字」图标 + －/＋ 步进按钮（10% 一档，80%~140%）。
     *  改动立即 recreate 本页生效并恢复滚动位置；聊天页返回时自动应用。 */
    private void fontRow(LinearLayout col) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView("字"), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText("字体大小");
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        t.setSingleLine();
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        TextView s = new TextView(this);
        s.setText(fontScaleLabel());
        s.setTextColor(0xFF4D6BFE);
        sz(s, 10);
        s.setSingleLine();
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = dp(2);
        mid.addView(s, sl);

        TextView minus = stepBtn("－");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { nudgeFont(-0.1f); }
        });
        row.addView(minus, new LinearLayout.LayoutParams(dp(34), dp(38)));

        TextView plus = stepBtn("＋");
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { nudgeFont(0.1f); }
        });
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(34), dp(38));
        pl.leftMargin = dp(6);
        row.addView(plus, pl);

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        col.addView(row);
    }

    /** －/＋ 小按钮 */
    private TextView stepBtn(String ch) {
        TextView b = new TextView(this);
        b.setText(ch);
        b.setTextColor(0xFFFFFFFF);
        sz(b, 16);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF2A3346);
        g.setCornerRadius(dp(12));
        b.setBackground(g);
        return b;
    }

    /** 当前字体比例标签 */
    private String fontScaleLabel() {
        return "界面文字 " + Math.round(ChatStore.getFontScale(this) * 100) + "%";
    }

    /** 步进字体比例：存偏好 → recreate 本页（新比例生效，滚动位置保留）。
     *  600ms 去抖：recreate 窗口切换瞬间 tap UP 可能穿透到新页面的按钮上，
     *  连锁触发多次步进（实测出现过一次 +0.1 变 +0.4）。 */
    private long lastNudgeAt = 0L;

    private void nudgeFont(float delta) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastNudgeAt < 600) return;
        lastNudgeAt = now;
        float cur = ChatStore.getFontScale(this);
        float nv = Math.round((cur + delta) * 10f) / 10f;
        if (nv < ChatStore.FONT_SCALE_MIN - 0.001f || nv > ChatStore.FONT_SCALE_MAX + 0.001f) {
            toast(nv < ChatStore.FONT_SCALE_MIN ? "已是最小字号" : "已是最大字号");
            return;
        }
        ChatStore.setFontScale(this, nv);
        resumeScrollY = scroll.getScrollY();
        toast("字体 " + Math.round(nv * 100) + "%");
        recreate();
    }

    private String loginSubtitle() {
        return ChatStore.getUserToken(this).length() > 0 ? "已登录" : "未登录";
    }

    private String qbSubtitle() {
        return "单击：" + ChatStore.quickActionLabel(ChatStore.getQuickAction(this, 1))
                + "｜2：" + ChatStore.quickActionLabel(ChatStore.getQuickAction(this, 2))
                + "｜4：" + ChatStore.quickActionLabel(ChatStore.getQuickAction(this, 4));
    }

    private String ppSubtitle() {
        return ChatStore.PHOTO_PROMPT_COUNT + " 条可编辑";
    }

    private String sessSubtitle() {
        return ChatStore.listSessions(this).size() + " 个会话";
    }

    /** 菜单行：色块图标 + 标题 + 副标题 + › */
    private void menuRow(LinearLayout col, String icon, String title, String sub, final int target) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView(icon), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        if (sub != null && sub.length() > 0) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(0xFF7A8090);
            sz(s, 10);
            s.setSingleLine();
            s.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
            sl.topMargin = dp(2);
            mid.addView(s, sl);
        }

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextColor(0xFF7A8090);
        sz(arrow, 18);
        row.addView(arrow, new LinearLayout.LayoutParams(-2, -2));

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPage(target); }
        });
        col.addView(row);
    }

    /** 菜单行（跳外部 Activity） */
    private void menuRowIntent(LinearLayout col, String icon, String title, String sub,
                               final String pkg, final String cls) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(52));
        rl.topMargin = dp(8);
        row.setLayoutParams(rl);

        row.addView(iconView(icon), new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -2, 1f);
        ml.leftMargin = dp(10);
        row.addView(mid, ml);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EAF0);
        sz(t, 13);
        mid.addView(t, new LinearLayout.LayoutParams(-2, -2));

        if (sub != null && sub.length() > 0) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(0xFF7A8090);
            sz(s, 10);
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
            sl.topMargin = dp(2);
            mid.addView(s, sl);
        }

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextColor(0xFF7A8090);
        sz(arrow, 18);
        row.addView(arrow, new LinearLayout.LayoutParams(-2, -2));

        GradientDrawable rg = new GradientDrawable();
        rg.setColor(0xFF16171E);
        rg.setCornerRadius(dp(14));
        row.setBackground(rg);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent().setClassName(pkg, cls));
                } catch (Exception e) {
                    toast("未安装悬浮辅助点");
                }
            }
        });
        col.addView(row);
    }

    // ---------------------------------------------------------------- 登录页

    private void buildLogin() {
        LinearLayout col = frame("登录与账号", PAGE_MAIN);

        loginState = new TextView(this);
        sz(loginState, 11);
        loginState.setTextColor(0xFF9AA0AA);
        LinearLayout.LayoutParams lsl = new LinearLayout.LayoutParams(-2, -2);
        lsl.topMargin = dp(4);
        col.addView(loginState, lsl);

        tokenEdit = field(col, "userToken（官方登录凭证）", ChatStore.getUserToken(this));
        tokenEdit.setSingleLine(false);
        tokenEdit.setMinLines(2);
        tokenEdit.setGravity(Gravity.TOP);
        tokenEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        tokenEdit.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(52)));

        TextView verify = bigBtn("保存并验证", 0xFF4D6BFE, 0xFFFFFFFF, true);
        verify.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { verifyToken(); }
        });
        LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(-1, dp(44));
        vl.topMargin = dp(8);
        col.addView(verify, vl);

        TextView webLogin = bigBtn("网页授权登录", 0xFF334155, 0xFFFFFFFF, false);
        webLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, LoginActivity.class));
            }
        });
        LinearLayout.LayoutParams wll = new LinearLayout.LayoutParams(-1, dp(40));
        wll.topMargin = dp(6);
        col.addView(webLogin, wll);

        logoutBtn = bigBtn("退出登录", 0x33FFFFFF, 0xFF9AA0AA, false);
        logoutBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ChatStore.saveUserToken(SettingsActivity.this, "");
                ChatStore.clearWebSession(SettingsActivity.this);
                refreshLogin();
                toast("已退出官方账号");
            }
        });
        LinearLayout.LayoutParams lol = new LinearLayout.LayoutParams(-1, dp(40));
        lol.topMargin = dp(6);
        col.addView(logoutBtn, lol);

        TextView webHint = new TextView(this);
        webHint.setText("获取 Token：电脑浏览器打开 chat.deepseek.com 并登录，"
                + "按 F12 → Application → Local Storage → 复制 userToken 的 value 粘贴到上面"
                + "（直接粘贴整个 JSON 也行，会自动提取）。\n"
                + "也可推送到 /sdcard/watchai.conf：\ntoken=xxx");
        sz(webHint, 10);
        webHint.setTextColor(0xFF7A8090);
        webHint.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams whl = new LinearLayout.LayoutParams(-2, -2);
        whl.topMargin = dp(8);
        col.addView(webHint, whl);

        refreshLogin();
    }

    private void refreshLogin() {
        boolean hasToken = ChatStore.getUserToken(this).length() > 0;
        loginState.setText(hasToken ? "● 已登录官方账号" : "○ 未登录");
        loginState.setTextColor(hasToken ? 0xFF5AC868 : 0xFF9AA0AA);
        logoutBtn.setVisibility(hasToken ? View.VISIBLE : View.GONE);
    }

    /** 保存 token 并验证 */
    private void verifyToken() {
        String raw = tokenEdit.getText().toString().trim();
        if (raw.length() == 0) {
            toast("请先粘贴 userToken");
            return;
        }
        final String token = unwrapToken(raw);
        if (token.length() == 0) {
            toast("Token 格式不对");
            return;
        }
        ChatStore.saveUserToken(this, token);
        toast("正在验证…");
        DeepSeekWeb.verifyToken(this, token, new DeepSeekWeb.VerifyCB() {
            @Override public void onResult(boolean ok, String err) {
                if (ok) {
                    ChatStore.clearWebSession(SettingsActivity.this);
                    refreshLogin();
                    toast("验证通过，已登录");
                } else {
                    toast("验证失败" + (err != null && err.length() > 0 ? "：" + err : ""));
                }
            }
        });
    }

    /** 兼容浏览器 localStorage 的 JSON 包装：{"value":"xxx","__version":"0"} */
    static String unwrapToken(String raw) {
        String t = raw.trim();
        if (t.startsWith("{")) {
            try {
                org.json.JSONObject jo = new org.json.JSONObject(t);
                String v = jo.optString("value", "");
                if (v.length() > 0) return v.trim();
            } catch (Exception ignore) { }
        }
        // 去掉成对引号
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t = t.substring(1, t.length() - 1);
        }
        return t;
    }

    // ---------------------------------------------------------------- 快捷按钮页

    private void buildQB() {
        LinearLayout col = frame("快捷按钮（侧键连击）", PAGE_MAIN);

        qbRow(col, "单击（按下即触发）", 1);
        qbRow(col, "连击 2 下", 2);
        qbRow(col, "连击 4 下", 4);

        TextView qbHint = new TextView(this);
        qbHint.setText("相机界面内按侧键 = 快门，\n"
                + "由「相机侧键快门」设置控制。\n"
                + "相机外连击按本页配置触发：\n"
                + "单击默认\"无\"（正常关屏）。\n"
                + "触发时机：停止连击约 0.5 秒后。");
        sz(qbHint, 10);
        qbHint.setTextColor(0xFF7A8090);
        qbHint.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams qhl = new LinearLayout.LayoutParams(-2, -2);
        qhl.topMargin = dp(8);
        col.addView(qbHint, qhl);
    }

    /** 一档连击配置行：左侧档位标签 + 右侧当前功能，点整行循环切换功能（三选一） */
    private void qbRow(LinearLayout parent, String label, final int clicks) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(40));
        rl.topMargin = dp(6);
        row.setLayoutParams(rl);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xFF9AA0AA);
        sz(l, 12);
        row.addView(l, new LinearLayout.LayoutParams(-2, -2));

        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        final TextView btn = new TextView(this);
        sz(btn, 12);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(12), 0, dp(12), 0);
        paintQbBtn(btn, ChatStore.getQuickAction(this, clicks));
        row.addView(btn, new LinearLayout.LayoutParams(-2, dp(30)));

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String next = ChatStore.nextQuickAction(
                        ChatStore.getQuickAction(SettingsActivity.this, clicks));
                ChatStore.setQuickAction(SettingsActivity.this, clicks, next);
                paintQbBtn(btn, next);
                toast("连击" + clicks + "下：" + ChatStore.quickActionLabel(next));
            }
        });
        parent.addView(row);
    }

    private void paintQbBtn(TextView btn, String action) {
        btn.setText(ChatStore.quickActionLabel(action));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF4D6BFE);
        g.setCornerRadius(dp(15));
        btn.setBackground(g);
        btn.setTextColor(0xFFFFFFFF);
    }

    // ---------------------------------------------------------------- 拍照提问词页

    private void buildPP() {
        LinearLayout col = frame("拍照提问词（拍后选用）", PAGE_MAIN);

        final EditText[] pp = new EditText[ChatStore.PHOTO_PROMPT_COUNT];
        for (int i = 0; i < pp.length; i++) {
            pp[i] = field(col, "问法 " + (i + 1), ChatStore.getPhotoPrompt(this, i));
        }
        TextView savePp = bigBtn("保存提问词", 0xFF4D6BFE, 0xFFFFFFFF, true);
        savePp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                for (int i = 0; i < pp.length; i++)
                    ChatStore.setPhotoPrompt(SettingsActivity.this, i, pp[i].getText().toString());
                toast("已保存拍照提问词");
            }
        });
        LinearLayout.LayoutParams spl = new LinearLayout.LayoutParams(-1, dp(42));
        spl.topMargin = dp(6);
        col.addView(savePp, spl);
    }

    // ---------------------------------------------------------------- 会话管理页

    private void buildSess() {
        LinearLayout col = frame("会话管理", PAGE_MAIN);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);

        TextView newSess = bigBtn("＋ 新建", 0xFF4D6BFE, 0xFFFFFFFF, true);
        newSess.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (ChatStore.busy) { toast("请等待回复完成"); return; }
                ChatStore.newSession(SettingsActivity.this);
                refreshSessions();
                toast("已新建会话");
            }
        });
        btns.addView(newSess, new LinearLayout.LayoutParams(0, dp(42), 1f));

        TextView syncBtn = bigBtn("同步", 0xFF334155, 0xFFFFFFFF, false);
        syncBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { syncCloud(); }
        });
        LinearLayout.LayoutParams syl = new LinearLayout.LayoutParams(0, dp(42), 1f);
        syl.leftMargin = dp(6);
        btns.addView(syncBtn, syl);
        col.addView(btns, new LinearLayout.LayoutParams(-1, -2));

        sessionsBox = new LinearLayout(this);
        sessionsBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(sessionsBox, new LinearLayout.LayoutParams(-1, -2));

        TextView sessHint = new TextView(this);
        sessHint.setText("点会话切换到该会话，「删」移除。\n会话内容自动保存在本机。");
        sz(sessHint, 10);
        sessHint.setTextColor(0xFF7A8090);
        sessHint.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams shl = new LinearLayout.LayoutParams(-2, -2);
        shl.topMargin = dp(8);
        col.addView(sessHint, shl);

        refreshSessions();
    }

    /** 同步云端会话列表 → 导入本地（同 ws 复用，不重复） */
    private void syncCloud() {
        if (ChatStore.getUserToken(this).length() == 0) { toast("请先登录"); return; }
        toast("正在同步云端会话…");
        DeepSeekWeb.fetchCloudSessions(this, new DeepSeekWeb.SessionsCB() {
            @Override public void onResult(boolean ok, String err, org.json.JSONArray sessions) {
                if (isFinishing()) return;
                if (!ok) { toast("同步失败：" + err); return; }
                int n = 0;
                for (int i = 0; i < sessions.length(); i++) {
                    org.json.JSONObject s = sessions.optJSONObject(i);
                    if (s == null) continue;
                    String ws = s.optString("id", "");
                    if (ws.length() == 0) continue;
                    ChatStore.importCloudSession(SettingsActivity.this, ws,
                            s.optString("title", "会话"));
                    n++;
                }
                refreshSessions();
                toast("已同步 " + n + " 个云端会话");
            }
        });
    }

    /** 点了云端来源会话：先拉云端历史再切换 */
    private void openCloudSession(final String id, final String ws) {
        toast("正在拉取云端历史…");
        DeepSeekWeb.fetchCloudMessages(this, ws, new DeepSeekWeb.MessagesCB() {
            @Override public void onResult(boolean ok, String err, org.json.JSONObject bizData) {
                if (isFinishing()) return;
                if (ok) {
                    try {
                        org.json.JSONArray arr = bizData.optJSONArray("chat_messages");
                        java.util.List<ChatStore.Msg> msgs = new java.util.ArrayList<ChatStore.Msg>();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                org.json.JSONObject m = arr.optJSONObject(i);
                                if (m == null) continue;
                                String role = m.optString("role", "");
                                String text = "";
                                org.json.JSONArray frags = m.optJSONArray("fragments");
                                if (frags != null) {
                                    for (int k = 0; k < frags.length(); k++) {
                                        org.json.JSONObject f = frags.optJSONObject(k);
                                        if (f == null) continue;
                                        String t = f.optString("type", "");
                                        if ("REQUEST".equals(t) || "RESPONSE".equals(t)) {
                                            String c = f.optString("content", "");
                                            if (c.length() > 0) text = c;
                                        }
                                    }
                                }
                                if (text.length() == 0) continue;
                                msgs.add(new ChatStore.Msg(
                                        "USER".equals(role) ? "user" : "assistant", text));
                            }
                        }
                        long wparent = 0;
                        org.json.JSONObject cs = bizData.optJSONObject("chat_session");
                        if (cs != null) wparent = cs.optLong("current_message_id", 0);
                        ChatStore.fillFromCloud(SettingsActivity.this, id, msgs, wparent);
                    } catch (Exception ignore) { }
                } else {
                    toast("云端拉取失败，用本地缓存");
                }
                if (ChatStore.busy) { toast("请等待回复完成"); return; }
                ChatStore.switchSession(SettingsActivity.this, id);
                refreshSessions();
                toast("已切换会话");
            }
        });
    }

    /** 重建会话列表（当前会话 ● 高亮；点条目切换，「删」移除） */
    private void refreshSessions() {
        sessionsBox.removeAllViews();
        final String cur = ChatStore.getCurrentSessionId(this);
        List<ChatStore.SessMeta> list = ChatStore.listSessions(this);
        int shown = 0;
        for (final ChatStore.SessMeta s : list) {
            if (shown >= 8) break;   // 240 屏最多列 8 条，其余需先清理
            shown++;
            final boolean isCur = s.id.equals(cur);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, dp(36));
            rl.topMargin = dp(4);
            row.setLayoutParams(rl);

            TextView t = new TextView(this);
            t.setText((isCur ? "● " : "  ") + s.title);
            t.setTextColor(isCur ? 0xFF4D6BFE : 0xFFE8EAF0);
            if (isCur) t.setTypeface(Typeface.DEFAULT_BOLD);
            sz(t, 12);
            t.setSingleLine();
            t.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView del = new TextView(this);
            del.setText("删");
            del.setTextColor(0xFF9AA0AA);
            sz(del, 12);
            del.setGravity(Gravity.CENTER);
            GradientDrawable dg = new GradientDrawable();
            dg.setColor(0x22FFFFFF);
            dg.setCornerRadius(dp(13));
            del.setBackground(dg);
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (ChatStore.busy) { toast("请等待回复完成"); return; }
                    // 云端会话：同步删除服务器端
                    String ws = ChatStore.getSessionWs(SettingsActivity.this, s.id);
                    if (ws.length() > 0) DeepSeekWeb.deleteCloudSession(SettingsActivity.this, ws);
                    ChatStore.deleteSession(SettingsActivity.this, s.id);
                    refreshSessions();
                    toast("已删除会话");
                }
            });
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(32), dp(27));
            dl.leftMargin = dp(6);
            row.addView(del, dl);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (isCur) { toast("已是当前会话"); return; }
                    if (ChatStore.busy) { toast("请等待回复完成"); return; }
                    // 云端来源会话：先拉云端历史再切换（保持与云端一致）
                    String ws = ChatStore.getSessionWs(SettingsActivity.this, s.id);
                    if (ws.length() > 0 && ChatStore.isCloudSourced(SettingsActivity.this, s.id)) {
                        openCloudSession(s.id, ws);
                        return;
                    }
                    ChatStore.switchSession(SettingsActivity.this, s.id);
                    refreshSessions();
                    toast("已切换会话");
                }
            });
            sessionsBox.addView(row);
        }
    }

    // ---------------------------------------------------------------- 关于页

    private void buildAbout() {
        LinearLayout col = frame("关于", PAGE_MAIN);

        String info = "DeepSeek 手表版\n"
                + "240×240 方屏安卓手表（Archos teemo）\n"
                + "文字聊天 · 拍照识别 · 语音输入\n\n"
                + "仅官方账号模式（chat.deepseek.com\n私有协议完整移植）\n\n"
                + "屏幕连点 3 下进设置\n"
                + "电源键连击 2/4 下触发快捷功能\n\n"
                + "屏幕连点 3 下 = 在聊天页快速点三下";
        TextView tv = new TextView(this);
        tv.setText(info);
        sz(tv, 11);
        tv.setTextColor(0xFF9AA0AA);
        tv.setLineSpacing(0, 1.25f);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2);
        tl.topMargin = dp(10);
        col.addView(tv, tl);
    }

    // ---------------------------------------------------------------- 控件

    private EditText field(LinearLayout col, String label, String value) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xFF9AA0AA);
        sz(l, 11);
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(-2, -2);
        ll.topMargin = dp(8);
        col.addView(l, ll);

        EditText e = new EditText(this);
        e.setText(value);
        sz(e, 12);
        e.setTextColor(0xFFFFFFFF);
        e.setSingleLine();
        e.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF1B1B22);
        g.setCornerRadius(dp(10));
        e.setBackground(g);
        col.addView(e, new LinearLayout.LayoutParams(-1, dp(38)));
        return e;
    }

    /** 全宽大按钮 */
    private TextView bigBtn(String text, int bg, int fg, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        sz(t, 14);
        t.setTextColor(fg);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(19));
        t.setBackground(g);
        return t;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
