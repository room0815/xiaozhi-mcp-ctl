package com.zhuyifeimeng.xiaozhimcp;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements Mcp.Obs {

    private static final int P_AGENTS = 0, P_SETTINGS = 1, P_ADD = 2, P_DETAIL = 3,
            P_PERMS = 4, P_ABOUT = 5, P_DOC = 6, P_DANMU = 7, P_GATE = 8, P_TOOLS = 9, P_KEEP = 10,
            P_PHOTO = 11, P_AUTOINIT = 12, P_FEEDBACK = 13;

    private FrameLayout pageHost;
    private LinearLayout navBar;
    private TextView navA, navB;

    private final ArrayDeque<Object[]> stack = new ArrayDeque<>();
    private int page = P_AGENTS;
    private String arg = "";
    private List<Store.Agent> agents;

    private String pendingFeature = "";
    private TextView logView;
    private String dyMsg = "";

    private static final int REQ_PERM = 23, REQ_NOTIFY = 24;

    // ============================ 生命周期 ============================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.setStatusBarColor(U.BG);
        w.setNavigationBarColor(U.BG);

        agents = Store.load(this);

        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        int sb = statusBar();
        root.setPadding(0, sb, 0, 0);

        pageHost = new FrameLayout(this);
        root.addView(pageHost, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));
        navBar = buildNav();
        root.addView(navBar, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 62)));

        setContentView(root);

        Mcp.watch(this);
        Ctl.ensure(this);
        render();
        autoUpdate();
        toolTestHook();
    }

    /**
     * 仅用于本机自测：从桌面图标带参数启动，直接跑一个接口。
     * 正式包要带 --es t ok 才放行。
     */
    private void toolTestHook() {
        Intent it = getIntent();
        if (it == null) return;
        if (!BuildConfig.DEBUG && !"ok".equals(it.getStringExtra("t"))) return;
        final String tool = it.getStringExtra("tool");
        if (tool == null) return;
        it.removeExtra("tool");
        final String q = it.getStringExtra("q");
        final String cName = it.getStringExtra("c");
        final String mText = it.getStringExtra("m");
        final String wWhich = it.getStringExtra("w");
        new Thread(() -> {
            // 华为真机会把三方应用的 Log 输出整段吞掉，logcat 里什么都看不到。
            // 所以自测结果同时写一份到 files/tooltest.log，adb 用 run-as cat 就能查。
            try {
                java.io.File f = new java.io.File(getFilesDir(), "tooltest.log");
                if (f.exists()) f.delete();
            } catch (Throwable ignored) {}
            String[] many = q == null ? new String[]{null} : q.split("\\|\\|");
            for (String one : many) {
                try {
                    org.json.JSONObject a = new org.json.JSONObject();
                    if (one != null) a.put("query", one.trim());
                    if (cName != null) a.put("contact", cName);
                    if (mText != null) a.put("message", mText);
                    if (wWhich != null) a.put("which", wWhich);
                    tlog("开始 " + tool + " a11y=" + Perms.a11yOn(this) + " wxReady=" + Wx.ready()
                            + " which=" + wWhich);
                    long t0 = System.currentTimeMillis();
                    String r = Tools.raw(getApplicationContext(), tool, a);
                    android.util.Log.i("WXTEST", "TOOL " + tool + " (" + (System.currentTimeMillis() - t0) + "ms)\n" + r);
                    tlog("结果 " + (System.currentTimeMillis() - t0) + "ms\n" + r);
                } catch (Throwable e) {
                    android.util.Log.e("WXTEST", "TOOL 异常 " + e, e);
                    tlog("异常 " + e);
                }
            }
        }, "tool-test").start();
    }

    /** 自测落盘：一条一行，方便 adb 取回。 */
    private void tlog(String s) {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "tooltest.log");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            String line = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.CHINA)
                    .format(new java.util.Date()) + " " + s + "\n";
            out.write(line.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        wxTestHook();
        toolTestHook();
    }

    /** 仅调试包可用：带 wxtest 启动时，直接跑一次微信发送并把结果打到日志里。 */
    private void wxTestHook() {
        if (!BuildConfig.DEBUG) return;
        Intent it = getIntent();
        if (it == null || !it.getBooleanExtra("wxtest", false)) return;
        it.removeExtra("wxtest");
        // 「wxclip」= 只把文字放进剪贴板，用来单独验证「长按 → 粘贴」这条路
        final String clip = it.getStringExtra("wxclip");
        if (clip != null) {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            String readBack = "没读到";
            boolean set = false;
            try {
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("wx", clip));
                    set = true;
                    android.content.ClipData back = cm.getPrimaryClip();
                    if (back != null && back.getItemCount() > 0) {
                        CharSequence t = back.getItemAt(0).getText();
                        readBack = t == null ? "空文本" : t.toString();
                    } else {
                        readBack = "剪贴板为空";
                    }
                }
            } catch (Throwable e) {
                readBack = "异常 " + e;
            }
            String line = "clip set=" + set + " 目标=" + clip + " 读回=" + readBack;
            android.util.Log.i("WXTEST", line);
            toast(line);
            return;
        }
        final String ct = it.getStringExtra("c");
        final String mg = it.getStringExtra("m");
        final String wh = it.getStringExtra("w");
        toast("微信测试开始：" + ct);
        new Thread(() -> {
            Wx.Result r;
            try {
                r = Wx.send(this, ct, mg, wh, 25000);
            } catch (Throwable e) {
                r = null;
                android.util.Log.e("WXTEST", "异常 " + e, e);
            }
            final String line = r == null ? "异常" : ("code=" + r.code + " text=" + r.text);
            android.util.Log.i("WXTEST", line);
            runOnUiThread(() -> toast("微信测试结果 " + line));
        }, "wx-test").start();
    }


    @Override
    protected void onResume() {
        super.onResume();
        agents = Store.load(this);
        if (!pendingFeature.isEmpty()) {
            Store.Agent a = Store.byId(this, arg);
            Store.Feat f = Store.feat(pendingFeature);
            if (a != null && f != null && granted(f)) {
                applyFeature(a, f, true);
                pendingFeature = "";
                toast("已开启：" + f.name);
            }
        }
        render();
        if (agreed()) {
            askNotifyOnce();
            syncPermChange();
        }
        wxTestHook();
    }

    /**
     * 权限状态变了（用户刚去系统设置里允许过），就把长连接重建一遍。
     * 否则小智手里还是旧的接口清单，会出现「明明给了权限还说没给」的误会。
     */
    private void syncPermChange() {
        String sig = permSig();
        String old = sp().getString("perm_sig", "");
        if (sig.equals(old)) return;
        sp().edit().putString("perm_sig", sig).apply();
        if (old.isEmpty()) return;
        Mcp.dropAll();
        Ctl.ensure(this);
        Ctl.sync(this);
        if (page == P_PERMS || page == P_KEEP) render();
    }

    private String permSig() {
        StringBuilder sb = new StringBuilder();
        for (Perms.Item it : Perms.items()) sb.append(it.ok(this) ? '1' : '0');
        sb.append(Perms.batteryOk(this) ? '1' : '0').append(Perms.overlayOk(this) ? '1' : '0');
        return sb.toString();
    }

    @Override
    protected void onDestroy() {
        Mcp.unwatch(this);
        super.onDestroy();
    }

    private int statusBar() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : U.dp(this, 24);
    }

    private SharedPreferences sp() {
        return getSharedPreferences("mcp", MODE_PRIVATE);
    }

    // ============================ 页面栈 ============================

    private void go(int p, String a) {
        stack.push(new Object[]{page, arg});
        page = p;
        arg = a == null ? "" : a;
        render();
        U.fadeIn(pageHost);
    }

    private void tab(int p) {
        stack.clear();
        page = p;
        arg = "";
        render();
    }

    @Override
    public void onBackPressed() {
        // 没同意协议：看协议正文时返回回到门禁；在门禁上按返回只是切到后台，回到前台还是这张页
        if (!agreed()) {
            if (page == P_DOC && !stack.isEmpty()) {
                Object[] s = stack.pop();
                page = (int) s[0];
                arg = (String) s[1];
                render();
            } else {
                moveTaskToBack(true);
            }
            return;
        }
        if (page == P_AGENTS || page == P_SETTINGS) {
            if (page == P_SETTINGS) {
                tab(P_AGENTS);
                return;
            }
            super.onBackPressed();
            return;
        }
        if (!stack.isEmpty()) {
            Object[] s = stack.pop();
            page = (int) s[0];
            arg = (String) s[1];
            render();
        } else {
            tab(P_AGENTS);
        }
    }

    private boolean agreed() {
        return sp().getBoolean("agree_v2", false);
    }

    /** 首次同意后要一次通知权限，后台常驻通知才看得见（Android 13 起需要）。 */
    private void askNotifyOnce() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (Perms.has(this, "android.permission.POST_NOTIFICATIONS")) return;
        if (sp().getBoolean("asked_notify", false)) return;
        sp().edit().putBoolean("asked_notify", true).apply();
        try {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIFY);
        } catch (Throwable ignored) {}
    }

    private void render() {
        // 协议是硬门禁：只要没同意，任何页面都渲染成协议页
        if (!agreed() && page != P_DOC) page = P_GATE;
        View v;
        switch (page) {
            case P_SETTINGS: v = viewSettings(); break;
            case P_ADD: v = viewAdd(); break;
            case P_DETAIL: v = viewDetail(); break;
            case P_PERMS: v = viewPerms(); break;
            case P_ABOUT: v = viewAbout(); break;
            case P_DOC: v = viewDoc(); break;
            case P_DANMU: v = viewDanmu(); break;
            case P_TOOLS: v = viewTools(); break;
            case P_KEEP: v = viewKeep(); break;
            case P_PHOTO: v = viewPhoto(); break;
            case P_AUTOINIT: v = viewAutoInit(); break;
            case P_FEEDBACK: v = viewFeedback(); break;
            case P_GATE: v = viewGate(); break;
            default: v = viewAgents();
        }
        pageHost.removeAllViews();
        pageHost.addView(v);
        boolean main = page == P_AGENTS || page == P_SETTINGS;
        navBar.setVisibility(main ? View.VISIBLE : View.GONE);
        if (navA != null) {
            navA.setTextColor(page == P_AGENTS ? U.TXT : U.DIM);
            navA.setTypeface(null, page == P_AGENTS ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            navB.setTextColor(page == P_SETTINGS ? U.TXT : U.DIM);
            navB.setTypeface(null, page == P_SETTINGS ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    // ============================ 通用组件 ============================

    private LinearLayout buildNav() {
        LinearLayout bar = U.col(this);
        bar.setBackgroundColor(0xFF0D131F);
        View line = new View(this);
        line.setBackgroundColor(U.LINE);
        LinearLayout wrap = U.row(this);

        navA = U.tv(this, "智能体", 15, U.TXT, true);
        navA.setGravity(Gravity.CENTER);
        navA.setOnClickListener(v -> tab(P_AGENTS));
        navB = U.tv(this, "设置", 15, U.DIM, false);
        navB.setGravity(Gravity.CENTER);
        navB.setOnClickListener(v -> tab(P_SETTINGS));
        wrap.addView(navA, U.lpW(1, ViewGroup.LayoutParams.MATCH_PARENT));
        wrap.addView(navB, U.lpW(1, ViewGroup.LayoutParams.MATCH_PARENT));

        bar.addView(line, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        bar.addView(wrap, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));
        return bar;
    }

    private void fillCard(View v) {
        GradientDrawable fill = U.stroke(U.CARD, U.LINE, 18, 1, this);
        GradientDrawable mask = U.bg(Color.WHITE, 18, this);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x30FFFFFF), fill, mask));
    }

    private void fillCard2(View v, int radius) {
        GradientDrawable fill = U.stroke(U.CARD2, U.LINE, radius, 1, this);
        GradientDrawable mask = U.bg(Color.WHITE, radius, this);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x30FFFFFF), fill, mask));
    }

    private LinearLayout topBar(String title) {
        LinearLayout bar = U.row(this);
        U.pad(bar, 12, 8, 16, 8);
        TextView back = U.tv(this, "返回", 15, U.BRAND, false);
        U.pad(back, 6, 8, 10, 8);
        back.setOnClickListener(v -> onBackPressed());
        bar.addView(back);
        TextView t = U.tv(this, title, 19, U.TXT, true);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(U.dp(this, 4), 0, 0, 0);
        bar.addView(t, lp);
        return bar;
    }

    private TextView bigButton(String text, View.OnClickListener l) {
        TextView b = U.tv(this, text, 17, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(U.grad(U.BRAND, U.BRAND2, 16, this));
        b.setLayoutParams(U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 52)));
        b.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            l.onClick(v);
        });
        return b;
    }

    private TextView ghostButton(String text, View.OnClickListener l) {
        TextView b = U.tv(this, text, 15, U.SUB, false);
        b.setGravity(Gravity.CENTER);
        b.setBackground(U.stroke(U.CARD2, U.LINE, 14, 1, this));
        b.setPadding(0, U.dp(this, 14), 0, U.dp(this, 14));
        b.setOnClickListener(l);
        return b;
    }

    private EditText input(String hint, boolean multi) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(U.DIM);
        e.setTextColor(U.TXT);
        e.setTextSize(16);
        e.setBackground(U.stroke(U.CARD2, U.LINE, 14, 1, this));
        e.setPadding(U.dp(this, 16), U.dp(this, 14), U.dp(this, 16), U.dp(this, 14));
        e.setInputType(multi ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                : InputType.TYPE_CLASS_TEXT);
        if (!multi) e.setSingleLine(true);
        return e;
    }

    private LinearLayout sectionTitle(String text) {
        TextView t = U.tv(this, text, 13, U.DIM, true);
        U.pad(t, 2, 18, 0, 8);
        LinearLayout l = U.col(this);
        l.addView(t);
        return l;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ============================ 智能体列表 ============================

    private View viewAgents() {
        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(U.BG);
        sc.setFillViewport(true);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 20, 20, 24);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = U.tv(this, "小智 MCP 控制台", 25, U.TXT, true);
        c.addView(title);
        TextView sub = U.tv(this, "手机能力已接入，对着小智说话就能用", 13, U.SUB, false);
        U.pad(sub, 0, 8, 0, 0);
        c.addView(sub);

        int online = 0;
        for (Store.Agent a : agents) if (Mcp.stateOf(a.id) == Mcp.ONLINE) online++;
        LinearLayout strip = U.row(this);
        strip.setBackground(U.stroke(0xFF10203A, 0xFF1D3557, 14, 1, this));
        U.pad(strip, 14, 12, 14, 12);
        LinearLayout.LayoutParams sp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.setMargins(0, U.dp(this, 16), 0, U.dp(this, 6));
        strip.addView(U.dot(this, online > 0 ? U.OK : U.DIM, 8));
        TextView st = U.tv(this, online > 0
                ? ("运行中 · " + online + " 个智能体在线，后台不会掉线")
                : "待连接 · 添加接入点后自动连上小智", 13, online > 0 ? 0xFFCBDCFF : U.SUB, false);
        LinearLayout.LayoutParams stp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        stp.setMargins(U.dp(this, 10), 0, 0, 0);
        strip.addView(st, stp);
        c.addView(strip, sp);

        if (agents.isEmpty()) {
            LinearLayout empty = U.col(this);
            empty.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
            U.pad(empty, 20, 26, 20, 26);
            empty.addView(U.tv(this, "还没有智能体", 17, U.TXT, true));
            TextView d = U.tv(this, "去小智官方后台复制 MCP 接入点地址，\n粘贴到这里就能让手机听小智的话。", 13, U.SUB, false);
            U.pad(d, 0, 10, 0, 18);
            empty.addView(d);
            TextView b = bigButton("添加第一个智能体", v -> go(P_ADD, ""));
            empty.addView(b);
            LinearLayout.LayoutParams ep = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ep.setMargins(0, U.dp(this, 18), 0, 0);
            c.addView(empty, ep);
            return sc;
        }

        LinearLayout grid = U.col(this);
        LinearLayout.LayoutParams gp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gp.setMargins(0, U.dp(this, 10), 0, 0);
        c.addView(grid, gp);

        int n = agents.size() + 1; // 末尾"添加"卡
        for (int i = 0; i < n; i += 2) {
            LinearLayout row = U.row(this);
            row.setGravity(Gravity.TOP);
            row.addView(buildCell(i), cellLp(0));
            row.addView(buildCell(i + 1), cellLp(10));
            LinearLayout.LayoutParams rp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.setMargins(0, U.dp(this, 10), 0, 0);
            grid.addView(row, rp);
        }
        return sc;
    }

    private LinearLayout.LayoutParams cellLp(int leftMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, U.dp(this, 160));
        p.weight = 1;
        p.setMargins(U.dp(this, leftMargin), 0, 0, 0);
        return p;
    }

    private View buildCell(int index) {
        if (index >= agents.size()) return addCell();
        Store.Agent a = agents.get(index);
        LinearLayout card = U.col(this);
        fillCard(card);
        card.setPadding(U.dp(this, 15), U.dp(this, 14), U.dp(this, 15), U.dp(this, 14));
        card.setMinimumHeight(U.dp(this, 150));
        card.setClickable(true);
        card.setFocusable(true);
        card.setContentDescription(a.label(index) + "，" + statusText(a) + "，点进查看功能配置");
        final int idx = index;
        card.setOnClickListener(v -> go(P_DETAIL, a.id));

        int st = Mcp.stateOf(a.id);
        LinearLayout head = U.row(this);
        head.addView(U.dot(this, st == Mcp.ONLINE ? U.OK : st == Mcp.CONNECTING ? U.WARN : st == Mcp.ERROR ? U.BAD : U.DIM, 7));
        TextView stv = U.tv(this, statusText(a), 11, st == Mcp.ONLINE ? U.OK : st == Mcp.ERROR ? U.BAD : U.DIM, false);
        LinearLayout.LayoutParams stp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        stp.setMargins(U.dp(this, 6), 0, 0, 0);
        head.addView(stv, stp);
        card.addView(head);

        TextView nm = U.tv(this, a.label(index), 18, U.TXT, true);
        nm.setMaxLines(2);
        nm.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.setMargins(0, U.dp(this, 10), 0, 0);
        card.addView(nm, nlp);

        TextView url = U.tv(this, shortUrl(a.url), 11, U.DIM, false);
        url.setSingleLine(true);
        url.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams ulp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.setMargins(0, U.dp(this, 6), 0, 0);
        card.addView(url, ulp);

        LinearLayout.LayoutParams filler = U.lpW(1, 0);
        card.addView(new View(this), filler);

        TextView feat = U.tv(this, "已启用 " + a.onCount() + " 项能力", 11, 0xFF8FB6FF, false);
        card.addView(feat);
        return card;
    }

    private View addCell() {
        LinearLayout card = U.col(this);
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x00000000);
        d.setCornerRadius(U.dp(this, 18));
        d.setStroke(U.dp(this, 1), 0xFF2A3852, U.dp(this, 6), U.dp(this, 5));
        card.setBackground(d);
        card.setMinimumHeight(U.dp(this, 150));
        card.setGravity(Gravity.CENTER);
        card.setClickable(true);
        card.setFocusable(true);
        card.setContentDescription("添加智能体");
        card.setOnClickListener(v -> go(P_ADD, ""));
        TextView plus = U.tv(this, "＋", 30, 0xFF7FA6FF, false);
        plus.setGravity(Gravity.CENTER);
        card.addView(plus);
        TextView t = U.tv(this, "添加智能体", 13, U.SUB, false);
        t.setGravity(Gravity.CENTER);
        U.pad(t, 0, 6, 0, 0);
        card.addView(t);
        return card;
    }

    private int indexOfAgent(Store.Agent a) {
        if (a == null) return 0;
        for (int i = 0; i < agents.size(); i++) if (agents.get(i).id.equals(a.id)) return i;
        return 0;
    }

    private String statusText(Store.Agent a) {
        switch (Mcp.stateOf(a.id)) {
            case Mcp.ONLINE: return "在线";
            case Mcp.CONNECTING: return "连接中";
            case Mcp.ERROR: return "未连上";
            default: return "未启动";
        }
    }

    private String shortUrl(String url) {
        if (url == null) return "";
        String u = url.replace("wss://", "").replace("ws://", "");
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q) + "…";
        return u;
    }

    // ============================ 添加智能体 ============================

    private View viewAdd() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("添加智能体"));

        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 8, 20, 24);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        c.addView(U.tv(this, "名称", 13, U.SUB, true));
        EditText name = input("可留空，留空按编号命名", false);
        LinearLayout.LayoutParams p1 = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p1.setMargins(0, U.dp(this, 8), 0, 0);
        c.addView(name, p1);

        TextView label = U.tv(this, "MCP 接入点地址", 13, U.SUB, true);
        U.pad(label, 0, 20, 0, 0);
        c.addView(label);
        EditText url = input("wss://api.xiaozhi.me/mcp/?token=…", true);
        url.setMinLines(3);
        url.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams p2 = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p2.setMargins(0, U.dp(this, 8), 0, 0);
        c.addView(url, p2);

        LinearLayout tip = U.col(this);
        tip.setBackground(U.stroke(0xFF101A2B, 0xFF1D3557, 14, 1, this));
        U.pad(tip, 14, 12, 14, 12);
        tip.addView(U.tv(this, "从哪里拿地址", 13, 0xFFCBDCFF, true));
        TextView td = U.tv(this, "小智官方后台 → 智能体 → MCP 接入点，复制那串 wss:// 开头的地址完整粘贴进来。它相当于手机和小智之间的钥匙，只保存在本机。", 12, U.SUB, false);
        U.pad(td, 0, 6, 0, 0);
        tip.addView(td);
        LinearLayout.LayoutParams tp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.setMargins(0, U.dp(this, 18), 0, 0);
        c.addView(tip, tp);

        TextView create = bigButton("创建并连接", v -> {
            String nm = name.getText().toString().trim();
            String u = url.getText().toString().trim();
            if (u.isEmpty() || !(u.startsWith("ws://") || u.startsWith("wss://"))) {
                toast("请粘贴完整的 wss:// 接入点地址");
                url.requestFocus();
                return;
            }
            Store.Agent a = Store.create(nm, u);
            List<Store.Agent> list = Store.load(this);
            list.add(a);
            Store.save(this, list);
            agents = Store.load(this);
            pendingFeature = "";
            toast("已创建，正在连接…");
            Mcp.ensure(this, a);
            Ctl.ensure(this);
            stack.clear();
            page = P_AGENTS;
            arg = "";
            render();
        });
        LinearLayout.LayoutParams cp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 52));
        cp.setMargins(0, U.dp(this, 22), 0, 0);
        c.addView(create, cp);

        TextView note = U.tv(this, "创建后可以点开卡片，逐个开关想给小智用的能力。", 12, U.DIM, false);
        note.setGravity(Gravity.CENTER);
        U.pad(note, 0, 14, 0, 0);
        c.addView(note);
        return root;
    }

    // ============================ 智能体详情 / 功能配置 ============================

    private View viewDetail() {
        final Store.Agent a = Store.byId(this, arg);
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        if (a == null) {
            root.addView(topBar("智能体"));
            root.addView(U.tv(this, "这个智能体不存在了。", 15, U.SUB, false));
            return root;
        }
        int idx = indexOfAgent(a);
        root.addView(topBar(a.label(idx)));

        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 28);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        // 状态卡
        LinearLayout st = U.col(this);
        fillCard2(st, 18);
        U.pad(st, 16, 14, 16, 14);
        LinearLayout r1 = U.row(this);
        int state = Mcp.stateOf(a.id);
        r1.addView(U.dot(this, state == Mcp.ONLINE ? U.OK : state == Mcp.CONNECTING ? U.WARN : state == Mcp.ERROR ? U.BAD : U.DIM, 8));
        TextView sv = U.tv(this, statusText(a) + (Mcp.errOf(a.id).isEmpty() ? "" : " · " + Mcp.errOf(a.id)), 13,
                state == Mcp.ONLINE ? U.OK : state == Mcp.ERROR ? U.BAD : U.SUB, false);
        LinearLayout.LayoutParams svp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        svp.setMargins(U.dp(this, 8), 0, 0, 0);
        r1.addView(sv, svp);
        st.addView(r1);
        TextView u = U.tv(this, a.url, 11, U.DIM, false);
        u.setMaxLines(2);
        U.pad(u, 0, 8, 0, 0);
        st.addView(u);

        LinearLayout acts = U.row(this);
        TextView re = ghostButton("重新连接", v -> {
            Mcp.drop(a.id);
            Mcp.ensure(this, a);
            toast("正在重新连接…");
            render();
        });
        acts.addView(re, U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView ren = ghostButton("重命名", v -> rename(a));
        LinearLayout.LayoutParams rnp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        rnp.setMargins(U.dp(this, 10), 0, 0, 0);
        acts.addView(ren, rnp);
        LinearLayout.LayoutParams ap = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.setMargins(0, U.dp(this, 12), 0, 0);
        st.addView(acts, ap);
        c.addView(st);

        // 功能配置
        LinearLayout ft = sectionTitle("功能配置");
        c.addView(ft);
        TextView fd = U.tv(this,
                "小智通过 MCP 调用这台手机：连接后它先拿到下面开着的中文接口清单（每项带一句说明），"
                        + "再按你说的话挑一个执行。关掉的小智看不见，也调不到。",
                12, U.DIM, false);
        fd.setLineSpacing(U.dp(this, 4), 1f);
        U.pad(fd, 2, 0, 0, 6);
        c.addView(fd);
        TextView allTools = U.tv(this, "查看全部接口说明  ›", 12.5f, U.BRAND, false);
        U.pad(allTools, 2, 0, 0, 8);
        allTools.setOnClickListener(v -> go(P_TOOLS, ""));
        allTools.setContentDescription("查看全部接口说明");
        c.addView(allTools);

        LinearLayout list = U.col(this);
        for (int i = 0; i < Store.FEATURES.length; i++) {
            Store.Feat f = Store.FEATURES[i];
            View row = featureRow(a, f);
            if (i > 0) {
                View div = U.divider(this);
                LinearLayout.LayoutParams dp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1);
                dp.setMargins(U.dp(this, 14), 0, 0, 0);
                list.addView(div, dp);
            }
            list.addView(row, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        c.addView(list, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 连接日志
        TextView lt = U.tv(this, "连接日志", 13, U.DIM, true);
        U.pad(lt, 2, 22, 0, 8);
        c.addView(lt);
        logView = U.tv(this, logText(a), 11, U.DIM, false);
        logView.setBackground(U.stroke(0xFF0D131F, U.LINE, 12, 1, this));
        logView.setPadding(U.dp(this, 12), U.dp(this, 10), U.dp(this, 12), U.dp(this, 10));
        c.addView(logView, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 删除
        TextView del = U.tv(this, "删除这个智能体", 15, U.BAD, false);
        del.setGravity(Gravity.CENTER);
        del.setBackground(U.stroke(0xFF1E1420, 0xFF5A2630, 14, 1, this));
        del.setPadding(0, U.dp(this, 14), 0, U.dp(this, 14));
        del.setOnClickListener(v -> confirmDelete(a));
        LinearLayout.LayoutParams dlp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(0, U.dp(this, 22), 0, 0);
        c.addView(del, dlp);
        return root;
    }

    private String logText(Store.Agent a) {
        Mcp m = Mcp.of(a.id);
        if (m == null) return "尚未建立连接";
        List<String> l = m.logs();
        if (l.isEmpty()) return "尚未建立连接";
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, l.size() - 12);
        for (int i = from; i < l.size(); i++) sb.append(l.get(i)).append("\n");
        return sb.toString().trim();
    }

    private View featureRow(Store.Agent a, Store.Feat f) {
        LinearLayout row = U.row(this);
        U.pad(row, 2, 12, 2, 12);

        LinearLayout texts = U.col(this);
        TextView name = U.tv(this, f.name, 16, U.TXT, false);
        texts.addView(name);
        String sub = f.desc + (f.a11y ? "（无障碍）" : "");
        if ("danmu".equals(f.key)) {
            String r = Dy.savedRoom(this);
            sub = TextUtils.isEmpty(r) ? "还没设置直播间，点这里粘贴分享链接" : ("直播间：" + (TextUtils.isEmpty(Dy.savedName(this)) ? r : Dy.savedName(this)));
            texts.setClickable(true);
            texts.setFocusable(true);
            texts.setContentDescription("直播弹幕，" + sub + "，点进设置直播间");
            texts.setOnClickListener(v -> go(P_DANMU, ""));
            U.press(texts, 10, false);
        }
        TextView desc = U.tv(this, sub, 12, U.SUB, false);
        U.pad(desc, 0, 4, 0, 0);
        texts.addView(desc);
        row.addView(texts, U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT));

        Switch sw = new Switch(this);
        sw.setChecked(a.isOn(f.key));
        sw.setContentDescription(f.name);
        sw.setOnCheckedChangeListener((btn, checked) -> {
            if (checked) {
                if (granted(f)) {
                    applyFeature(a, f, true);
                } else {
                    askPermission(a, f, sw);
                }
            } else {
                applyFeature(a, f, false);
            }
        });
        row.addView(sw);
        row.setContentDescription(f.name + "，" + (a.isOn(f.key) ? "已开启" : "已关闭")
                + ("danmu".equals(f.key) ? "，点名称可设置直播间" : ""));
        return row;
    }

    private boolean granted(Store.Feat f) {
        if (f.a11y) return Perms.a11yOn(this);
        if (TextUtils.isEmpty(f.perm)) return true;
        return Perms.has(this, f.perm);
    }

    private void applyFeature(Store.Agent a, Store.Feat f, boolean on) {
        if (on) a.on.add(f.key);
        else a.on.remove(f.key);
        Store.saveOne(this, a);
        agents = Store.load(this);
        // 开关变了，接口清单也要跟着变：断开重连一次，小智下次拿到的才是新清单，
        // 也不会再拿着旧配置说「这项没开启」。
        Mcp.drop(a.id);
        Ctl.ensure(this);
        Ctl.sync(this);
        toast((on ? "已开启 " : "已关闭 ") + f.name);
        if (page == P_DETAIL) render();
    }

    private void askPermission(Store.Agent a, Store.Feat f, Switch sw) {
        String what = f.a11y ? "无障碍服务" : f.perm;
        String title = f.a11y ? "需要使用无障碍服务" : "需要使用「" + f.name + "」权限";
        String msg = f.a11y
                ? "开启后，小智才能在你叫它发微信时，自动在微信里找到联系人并发送消息。它不会读取你的聊天记录。\n\n现在打开系统的无障碍设置去允许吗？"
                : "允许后，小智能替你完成「" + f.name + "」相关的操作。系统会弹出授权窗口。\n\n现在去允许吗？";
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("去允许", (d, w) -> {
                    pendingFeature = f.key;
                    if (f.a11y) {
                        toast("找到「小智控制台·微信自动操作」并打开");
                        Perms.openA11y(this);
                    } else {
                        requestPermissions(new String[]{f.perm}, REQ_PERM);
                    }
                })
                .setNegativeButton("先不开", (d, w) -> sw.setChecked(false))
                .setOnCancelListener(d -> sw.setChecked(false))
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_NOTIFY) {
            boolean got = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            toast(got ? "通知已允许" : "没给通知权限，后台状态就看不见了，可以稍后在「后台保活」里再开");
            render();
            return;
        }
        if (code != REQ_PERM) return;
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        Store.Agent a = Store.byId(this, arg);
        Store.Feat f = Store.feat(pendingFeature);
        if (ok) {
            if (a != null && f != null) {
                applyFeature(a, f, true);
                toast("已开启：" + f.name);
            } else {
                toast("已允许，已生效");
                // 权限变了就重连一次，让小智手里的接口清单和本机保持一致
                Mcp.dropAll();
                Ctl.ensure(this);
                Ctl.sync(this);
                render();
            }
            pendingFeature = "";
        } else {
            pendingFeature = "";
            toast("没有拿到权限，这项能力暂时用不了");
            render();
        }
    }

    private void rename(Store.Agent a) {
        Dialog d = new Dialog(this);
        LinearLayout c = U.col(this);
        c.setBackgroundColor(U.BG);
        U.pad(c, 20, 18, 20, 16);
        c.addView(U.tv(this, "重命名智能体", 17, U.TXT, true));
        EditText e = input("留空则按编号命名", false);
        e.setText(a.name);
        LinearLayout.LayoutParams ep = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.setMargins(0, U.dp(this, 14), 0, 0);
        c.addView(e, ep);
        TextView ok = bigButton("保存", v -> {
            a.name = e.getText().toString().trim();
            Store.saveOne(this, a);
            agents = Store.load(this);
            d.dismiss();
            render();
        });
        LinearLayout.LayoutParams okp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 48));
        okp.setMargins(0, U.dp(this, 16), 0, 0);
        c.addView(ok, okp);
        d.setContentView(c);
        d.show();
    }

    private void confirmDelete(Store.Agent a) {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("删除「" + a.label(indexOfAgent(a)) + "」？")
                .setMessage("删除后这条接入点配置会从手机里移除，小智就联系不上这台手机了。")
                .setPositiveButton("删除", (d, w) -> {
                    Mcp.drop(a.id);
                    Store.remove(this, a.id);
                    agents = Store.load(this);
                    toast("已删除");
                    stack.clear();
                    page = P_AGENTS;
                    render();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ============================ 设置 ============================

    private View viewSettings() {
        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(U.BG);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 22, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        c.addView(U.tv(this, "设置", 25, U.TXT, true));

        c.addView(sectionTitle("权限与后台"));
        LinearLayout g1 = U.col(this);
        g1.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        g1.addView(row("权限设置", "短信、通话、通讯录、无障碍", "", v -> go(P_PERMS, "")), full());
        g1.addView(dividerIn());
        g1.addView(row("一键配置（无障碍）", "开启无障碍后，逐项带你把需要的权限打开，适配小米/华为/vivo/三星等",
                "", v -> go(P_AUTOINIT, "")), full());
        g1.addView(dividerIn());
        int missKeep = Perms.keepMissing(this);
        g1.addView(row("后台保活",
                missKeep == 0 ? "电池优化、后台弹出界面、通知都已就绪"
                        : ("还有 " + missKeep + " 项没开，开了后台才不会掉线"),
                missKeep == 0 ? "已就绪" : "去配置", v -> go(P_KEEP, "")), full());
        c.addView(g1, marginTop(10));

        c.addView(sectionTitle("工具"));
        LinearLayout gt = U.col(this);
        gt.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        String dyRoom = Dy.savedRoom(this);
        gt.addView(row("直播弹幕", TextUtils.isEmpty(dyRoom) ? "粘贴抖音直播间分享链接，自动识别房间号"
                        : ("当前直播间 " + (TextUtils.isEmpty(Dy.savedName(this)) ? dyRoom : Dy.savedName(this))),
                TextUtils.isEmpty(dyRoom) ? "去设置" : "已设置", v -> go(P_DANMU, "")), full());
        gt.addView(dividerIn());
        int wxCount = Wx.variants(this).size();
        gt.addView(row("微信分身", wxCount == 0 ? "没检测到微信"
                        : wxCount == 1 ? "检测到 1 个微信" : ("检测到 " + wxCount + " 个微信，发消息前会先问用哪个"),
                "", v -> info("微信分身", wxInfo())), full());
        gt.addView(dividerIn());
        gt.addView(row("微信自检", "发不出去时点这里，一次看清是哪一步不通", "开始", v -> wxSelfTest()), full());
        gt.addView(dividerIn());
        gt.addView(row("屏幕识别（OCR）", "离线读屏上的文字，截图不出手机；点这里当场自检",
                "自检", v -> ocrSelfTest()), full());
        gt.addView(dividerIn());
        gt.addView(row("拍照识别", "小智调用相机拍照，本机识别后只回传文字，不传照片",
                "", v -> go(P_PHOTO, "")), full());
        gt.addView(dividerIn());
        gt.addView(row("MCP 接口说明", "小智能调用的每一项能力与说明", "", v -> go(P_TOOLS, "")), full());
        c.addView(gt, marginTop(10));

        c.addView(sectionTitle("协议"));
        LinearLayout g2 = U.col(this);
        g2.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        g2.addView(row("用户协议", "", "", v -> go(P_DOC, "user")), full());
        g2.addView(dividerIn());
        g2.addView(row("隐私政策", "", "", v -> go(P_DOC, "privacy")), full());
        g2.addView(dividerIn());
        g2.addView(row("用户体验改进计划", Feedback.enabled(this) ? "已开启 · 可随时关闭" : "默认关闭 · 点此了解",
                Feedback.enabled(this) ? "已开启" : "关闭", v -> toggleUxPlan()), full());
        c.addView(g2, marginTop(10));

        c.addView(sectionTitle("反馈"));
        LinearLayout gf = U.col(this);
        gf.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        gf.addView(row("意见反馈", "遇到问题或想提建议？把日志和截图发给我们（发送前可勾选）",
                "", v -> go(P_FEEDBACK, "")), full());
        c.addView(gf, marginTop(10));

        c.addView(sectionTitle("关于"));
        LinearLayout g3 = U.col(this);
        g3.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        g3.addView(row("关于小智 MCP 控制台", "版本 " + Ota.name(this) + " · 检查更新", "", v -> go(P_ABOUT, "")), full());
        c.addView(g3, marginTop(10));

        TextView note = U.tv(this, "开发者：竹意飞梦", 12, U.DIM, false);
        note.setGravity(Gravity.CENTER);
        U.pad(note, 0, 22, 0, 0);
        c.addView(note);
        return sc;
    }

    // ============================ 用户体验改进计划 / 意见反馈 ============================

    /** 体验改进计划开关：切换前把规则讲清楚，符合用户协议。 */
    private void toggleUxPlan() {
        final boolean on = !Feedback.enabled(this);
        String msg = on
                ? "开启后，只有在你主动提交反馈、或系统检测到异常时，才会收集诊断日志用于改进体验。\n\n"
                + "不会收集你的短信正文、通话记录、通讯录联系人或微信聊天内容；接入点、手机号等敏感信息会在本机脱敏后再上传。\n\n"
                + "你可随时回来关闭。"
                : "关闭后不再为体验改进收集任何信息。你已经提交过的数据不会因此删除；如需删除请联系开发者。";
        sheet(on ? "开启用户体验改进计划？" : "关闭用户体验改进计划？", msg,
                on ? "开启" : "关闭", () -> {
                    Feedback.setEnabled(this, on);
                    toast(on ? "已开启，感谢你帮助改进体验" : "已关闭");
                    render();
                }, "取消", null);
    }

    private EditText fbText;
    private android.widget.CheckBox fbIncludeLogs, fbIncludeImage;
    private Uri fbImageUri;
    private static final int REQ_FB_IMAGE = 31;

    /** 意见反馈页：文字 + 可选日志 + 可选截图；发送前逐项确认，本地脱敏。 */
    private View viewFeedback() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("意见反馈"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 8, 20, 30);

        TextView intro = U.tv(this, "遇到问题或有建议，欢迎告诉我们。发送前你可以勾选要附带的内容，敏感信息会在本机自动脱敏。",
                13, U.SUB, false);
        intro.setLineSpacing(U.dp(this, 4), 1f);
        c.addView(intro, marginTop(4));

        fbText = input("描述你遇到的问题或建议…（手机号、接入点等会自动打码）", true);
        fbText.setMinLines(5);
        LinearLayout.LayoutParams tp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.setMargins(0, U.dp(this, 14), 0, 0);
        c.addView(fbText, tp);

        LinearLayout opts = U.col(this);
        opts.setBackground(U.stroke(U.CARD, U.LINE, 16, 1, this));
        U.pad(opts, 14, 6, 14, 6);
        LinearLayout.LayoutParams op = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        op.setMargins(0, U.dp(this, 12), 0, 0);

        fbIncludeLogs = new android.widget.CheckBox(this);
        fbIncludeLogs.setText("附带诊断日志（运行状态、错误堆栈，已脱敏）");
        fbIncludeLogs.setTextColor(U.TXT);
        fbIncludeLogs.setTextSize(13);
        fbIncludeLogs.setChecked(false);
        opts.addView(fbIncludeLogs, op);

        fbIncludeImage = new android.widget.CheckBox(this);
        fbIncludeImage.setText("附加一张截图（本机识别文字并涂抹后再发送）");
        fbIncludeImage.setTextColor(U.TXT);
        fbIncludeImage.setTextSize(13);
        fbIncludeImage.setChecked(false);
        LinearLayout.LayoutParams op2 = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        op2.setMargins(0, U.dp(this, 4), 0, 0);
        opts.addView(fbIncludeImage, op2);

        TextView pick = U.tv(this, "点这里从相册选择一张截图", 13, 0xFF8FB6FF, false);
        U.pad(pick, 0, 6, 0, 6);
        LinearLayout.LayoutParams pk = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pk.setMargins(0, U.dp(this, 8), 0, 0);
        pick.setOnClickListener(v -> {
            try {
                android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_PICK,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                it.setType("image/*");
                startActivityForResult(it, REQ_FB_IMAGE);
            } catch (Throwable e) {
                toast("无法打开相册");
            }
        });
        opts.addView(pick, pk);
        c.addView(opts, marginTop(12));

        TextView submit = U.tv(this, "提交反馈", 17, Color.WHITE, true);
        submit.setGravity(Gravity.CENTER);
        submit.setBackground(U.grad(U.BRAND, U.BRAND2, 14, this));
        U.pad(submit, 0, U.dp(this, 15), 0, U.dp(this, 15));
        LinearLayout.LayoutParams sp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.setMargins(0, U.dp(this, 18), 0, 0);
        submit.setOnClickListener(v -> confirmAndSendFeedback());
        c.addView(submit, sp);

        TextView tip = U.tv(this, "你的反馈仅用于定位问题与改进体验，加密存储，不用于广告或画像。发送前会再次让你确认。",
                11.5f, U.DIM, false);
        tip.setLineSpacing(U.dp(this, 3), 1f);
        LinearLayout.LayoutParams tpp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tpp.setMargins(0, U.dp(this, 14), 0, 0);
        c.addView(tip, tpp);

        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FB_IMAGE && res == RESULT_OK && data != null && data.getData() != null) {
            fbImageUri = data.getData();
            if (fbIncludeImage != null) fbIncludeImage.setChecked(true);
            toast("已选择截图，发送时会自动脱敏");
        }
    }

    /** 提交前确认：列出将要发送的内容，用户可再决定。 */
    private void confirmAndSendFeedback() {
        String text = fbText == null ? "" : fbText.getText().toString().trim();
        if (TextUtils.isEmpty(text) && !(fbIncludeLogs != null && fbIncludeLogs.isChecked())
                && fbImageUri == null) {
            toast("请写点内容，或勾选日志 / 截图");
            return;
        }
        StringBuilder sb = new StringBuilder("本次将发送以下内容（敏感信息已在本机脱敏）：\n");
        if (!TextUtils.isEmpty(text)) sb.append("\n· 你的文字：").append(Feedback.redact(text));
        if (fbIncludeLogs != null && fbIncludeLogs.isChecked()) sb.append("\n· 诊断日志（已脱敏）");
        if (fbImageUri != null) sb.append("\n· 一张截图（本机 OCR 涂抹后发送）");
        sb.append("\n\n确认发送吗？");
        sheet("确认发送反馈", sb.toString(), "发送", this::sendFeedback, "再改改", null);
    }

    private void sendFeedback() {
        String text = fbText == null ? "" : fbText.getText().toString().trim();
        JSONObject logs = new JSONObject();
        if (fbIncludeLogs != null && fbIncludeLogs.isChecked()) {
            try {
                logs.put("app", Ota.name(this));
                logs.put("code", Ota.code(this));
                logs.put("note", "用户勾选随反馈附带诊断信息");
            } catch (Throwable ignored) {}
        }
        final List<String> images = new ArrayList<>();
        if (fbImageUri != null) {
            Bitmap bm = Feedback.loadBitmap(this, fbImageUri);
            if (bm != null) {
                final int[] totalText = {0};
                Feedback.redactImage(this, bm, (jpeg, blocks) -> runOnUiThread(() -> {
                    if (jpeg != null) upload(text, logs, images, jpeg, blocks);
                    else toast("截图处理失败，已改为不附图发送");
                }));
                return;
            }
        }
        upload(text, logs, images, null, 0);
    }

    private void upload(String text, JSONObject logs, List<String> images, byte[] jpeg, int blocks) {
        if (jpeg != null) images.add(android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
        JSONObject payload = Feedback.build(this, "feedback", text, logs, Feedback.deviceInfo(this), images);
        toast("正在提交…");
        Feedback.submit(this, payload, (ok, msg) -> runOnUiThread(() -> {
            toast(msg);
            if (ok) {
                fbText = null; fbImageUri = null;
                go(P_SETTINGS, "");
            }
        }));
    }

    /** 微信分身的说明：检测到几个、小智会怎么问、系统分身空间为什么扫不到。 */
    private String wxInfo() {
        StringBuilder sb = new StringBuilder(Wx.summary(this));
        sb.append("\n\n发微信时：手机上有多个微信，小智会先把它们念给你听、问你用哪个（说「第一个微信」「微信2」都行）；");
        sb.append("只有一个就直接用，不会多问一遍。\n\n");
        sb.append("如果你用的是系统自带「应用分身」里的那个微信：系统把它放在另一个空间里，普通应用看不到、也打不开它。");
        sb.append("上面可能只显示 1 个微信，这是正常的。这种情况先自己点开那个微信分身，再让小智发消息就行；");
        sb.append("发消息、搜索联系人的动作仍然由本应用完成。");
        return sb.toString();
    }

    /** OCR 自检：当场截屏识别当前界面，用户自己就能看到识别结果对不对。 */
    /** 微信自检：把发不出去的真实原因一次说清，顺便复制到剪贴板。 */
    private void wxSelfTest() {
        try {
            String r = Wx.selfCheck(this);
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("微信自检", r));
            } catch (Throwable ignored) {}
            info("微信自检", r + "\n\n（这段已经复制到剪贴板，可以直接发给开发者看。）");
        } catch (Throwable e) {
            info("微信自检", "自检失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private void ocrSelfTest() {
        if (!Ocr.available()) {
            info("屏幕识别自检", "无障碍服务没开，截不了屏。\n\n请先到「设置 → 权限设置 → 无障碍服务」，"
                    + "打开「小智控制台·微信自动操作」，再回来点一次自检。");
            return;
        }
        toast("正在识别当前屏幕…");
        new Thread(() -> {
            final String r = Ocr.read(this, "", false);
            runOnUiThread(() -> info("屏幕识别自检",
                    "引擎：" + Ocr.engine() + "\n\n" + r));
        }, "ocr-selftest").start();
    }

    private View dividerIn() {
        View d = U.divider(this);
        LinearLayout.LayoutParams p = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        p.setMargins(U.dp(this, 16), 0, 0, 0);
        d.setLayoutParams(p);
        return d;
    }

    private LinearLayout.LayoutParams full() {
        return U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams marginTop(int dp) {
        LinearLayout.LayoutParams p = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, U.dp(this, dp), 0, 0);
        return p;
    }

    private View row(String title, String sub, String value, View.OnClickListener l) {
        return rowC(title, sub, value, U.DIM, l);
    }

    private View rowC(String title, String sub, String value, int valueColor, View.OnClickListener l) {
        LinearLayout r = U.row(this);
        U.pad(r, 16, 15, 16, 15);
        r.setClickable(true);
        r.setFocusable(true);
        r.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout t = U.col(this);
        t.addView(U.tv(this, title, 16, U.TXT, false));
        if (!TextUtils.isEmpty(sub)) {
            TextView s = U.tv(this, sub, 12, U.SUB, false);
            s.setLineSpacing(U.dp(this, 3), 1f);
            U.pad(s, 0, 4, 0, 0);
            t.addView(s);
        }
        r.addView(t, U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (!TextUtils.isEmpty(value)) {
            TextView v = U.tv(this, value, 12, valueColor, false);
            U.pad(v, U.dp(this, 8), 0, 0, 0);
            r.addView(v);
        } else {
            r.addView(U.tv(this, "›", 18, U.DIM, false));
        }
        r.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            if (l != null) l.onClick(v);
        });
        r.setContentDescription(title + (TextUtils.isEmpty(sub) ? "" : "，" + sub) + (TextUtils.isEmpty(value) ? "" : "，" + value));
        return r;
    }

    // ============================ 权限页 ============================

    private View viewPerms() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("权限设置"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView d = U.tv(this, "这里是本应用用到的全部权限，一项不漏。哪一项显示「未允许」，点它当场就能去开；"
                + "开完回来会自动生效，不用重启。标着「自动授予」的是安装时系统就给好的，不用管。", 12, U.SUB, false);
        d.setLineSpacing(U.dp(this, 4), 1f);
        U.pad(d, 2, 4, 0, 10);
        c.addView(d);

        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        List<Perms.Item> items = Perms.items();
        for (int i = 0; i < items.size(); i++) {
            Perms.Item it = items.get(i);
            if (i > 0) g.addView(dividerIn());
            final boolean ok = it.ok(this);
            String val = it.kind == 4 ? "自动授予" : (ok ? "已允许" : "未允许");
            int col = it.kind == 4 ? U.DIM : (ok ? U.OK : U.WARN);
            g.addView(rowC(it.name, it.desc, val, col, v -> permTap(it, ok)), full());
        }
        c.addView(g, marginTop(6));

        c.addView(sectionTitle("后台保活"));
        int miss = Perms.keepMissing(this);
        LinearLayout g2 = U.col(this);
        g2.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        g2.addView(row("电池优化", Perms.batteryOk(this) ? "已允许后台运行" : "不关它，息屏后系统会掐掉后台连接",
                Perms.batteryOk(this) ? "已允许" : "去设置", v -> go(P_KEEP, "")), full());
        g2.addView(dividerIn());
        g2.addView(row("自启动 / 后台弹出界面",
                miss == 0 ? "都已就绪，后台也能打开应用" : "厂商页面里单独允许，后台才能打开应用",
                miss == 0 ? "已就绪" : "还需设置", v -> go(P_KEEP, "")), full());
        c.addView(g2, marginTop(10));

        TextView tip = U.tv(this, "想看每一项的真实状态、想一项项直接去改，就进「后台保活」。", 12, U.DIM, false);
        U.pad(tip, 2, 14, 0, 0);
        c.addView(tip);
        return root;
    }

    /** 点权限项：已允许就说明白，没允许就当场申请；系统不再弹窗时直接带去应用权限页。 */
    private void permTap(final Perms.Item it, boolean ok) {
        if (it.kind == 4) {
            info(it.name, it.desc + "\n\n这项权限在安装时由系统自动授予，不需要手动开，也不会被系统回收。");
            return;
        }
        if (ok) {
            toast("「" + it.name + "」已经允许，小智可以直接用");
            return;
        }
        if (it.kind == 1) {
            toast("在无障碍列表里找到「小智控制台·微信自动操作」并打开");
            Perms.openA11y(this);
            return;
        }
        if (it.kind == 2) {
            toast("在「显示在其他应用上层」里允许本应用");
            Launch.askOverlay(this);
            return;
        }
        if (it.kind == 3) {
            toast("在「安装未知应用」里允许本应用");
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable e) {
                Perms.openAppDetail(this);
            }
            return;
        }
        if ("android.permission.POST_NOTIFICATIONS".equals(it.perm) && Build.VERSION.SDK_INT < 33) {
            toast("在通知设置里把「允许通知」打开");
            Perms.openNotifySettings(this);
            return;
        }
        // 问过一次还是没给，系统就不弹窗了，再点也没反应 —— 这时直接带去权限页。
        String asked = "asked_" + it.perm;
        if (sp().getBoolean(asked, false)) {
            toast("系统不再弹授权窗了，请在应用权限页里把「" + it.name + "」打开");
            Perms.openAppDetail(this);
            return;
        }
        sp().edit().putBoolean(asked, true).apply();
        pendingFeature = "";
        try {
            requestPermissions(new String[]{it.perm}, REQ_PERM);
        } catch (Throwable e) {
            Perms.openAppDetail(this);
        }
    }

    // ============================ 后台保活 ============================

    private View viewKeep() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("后台保活"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 28);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        final int miss = Perms.keepMissing(this);
        LinearLayout head = U.col(this);
        head.setBackground(U.stroke(miss == 0 ? 0xFF0F2318 : 0xFF101A2B,
                miss == 0 ? 0xFF1F4A34 : 0xFF1D3557, 16, 1, this));
        U.pad(head, 16, 14, 16, 14);
        head.addView(U.tv(this, miss == 0 ? "后台常驻已就绪" : ("还差 " + miss + " 项"),
                17, miss == 0 ? U.OK : 0xFFCBDCFF, true));
        TextView hd = U.tv(this, miss == 0
                ? "电池优化、后台弹出界面、通知都开好了，息屏后小智的连接不会掉。"
                : "下面标「未完成」的，点整行就能直接进系统页面改；改完回到这里状态会自己更新。",
                12.5f, U.SUB, false);
        hd.setLineSpacing(U.dp(this, 4), 1f);
        U.pad(hd, 0, 8, 0, 0);
        head.addView(hd);
        c.addView(head);

        c.addView(sectionTitle("逐项检查"));
        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        List<Perms.Keep> ks = Perms.keeps(this);
        for (int i = 0; i < ks.size(); i++) {
            final Perms.Keep k = ks.get(i);
            if (i > 0) g.addView(dividerIn());
            String val = k.state == 1 ? "已就绪" : k.state == 2 ? "未完成" : "需手动";
            int col = k.state == 1 ? U.OK : k.state == 2 ? U.WARN : U.DIM;
            String sub = k.desc + (TextUtils.isEmpty(k.path) ? "" : "\n" + k.path);
            g.addView(rowC(k.title, sub, val, col, v -> keepTap(k)), full());
        }
        c.addView(g, marginTop(6));

        TextView one = bigButton("一键去关电池优化", v -> keepBattery());
        LinearLayout.LayoutParams op = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 52));
        op.setMargins(0, U.dp(this, 18), 0, 0);
        c.addView(one, op);

        TextView two = ghostButton("打开厂商自启动 / 后台运行页", v -> {
            toast("在打开的页面里找到「小智MCP控制台」，允许自启动和后台运行");
            Perms.openAutoStart(this);
        });
        LinearLayout.LayoutParams tp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.setMargins(0, U.dp(this, 10), 0, 0);
        c.addView(two, tp);

        TextView note = U.tv(this,
                "还有两件系统没法替你做，但最好确认一下：\n"
                        + "1. 最近任务里给小智MCP控制台下拉上锁，防止点「一键清理」时被清掉。\n"
                        + "2. 设置 → 电池 → 更多电池设置 → 把「休眠时始终保持网络连接」打开。",
                12, U.DIM, false);
        note.setLineSpacing(U.dp(this, 4), 1f);
        U.pad(note, 2, 18, 0, 0);
        c.addView(note);
        return root;
    }

    private void keepTap(Perms.Keep k) {
        switch (k.kind) {
            case 1:
                keepBattery();
                break;
            case 2:
                toast("在打开的页面里找到「小智MCP控制台」，允许自启动和后台运行");
                Perms.openAutoStart(this);
                break;
            case 3:
                if (Perms.overlayOk(this)) {
                    toast("「显示在其他应用上层」已允许，后台也能打开应用");
                    return;
                }
                toast("把「允许显示在其他应用上层」打开");
                Launch.askOverlay(this);
                break;
            case 4:
                if (Perms.has(this, "android.permission.POST_NOTIFICATIONS")) {
                    toast("通知已允许");
                    return;
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    try {
                        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIFY);
                    } catch (Throwable e) {
                        Perms.openNotifySettings(this);
                    }
                } else {
                    toast("在通知设置里允许本应用通知");
                    Perms.openNotifySettings(this);
                }
                break;
            default:
                break;
        }
    }

    private void keepBattery() {
        if (Perms.batteryOk(this)) {
            toast("电池优化已经关掉了，后台能一直跑");
            return;
        }
        sheet("关闭电池优化",
                Perms.batteryTip(this) + "\n\n点「去关闭」会先弹系统的电池优化授权窗；"
                        + "如果一闪就没了、或者根本没弹，说明这台机器把它藏起来了，"
                        + "点「打开列表」在系统列表里把本应用改成「不限制」。",
                "去关闭",
                () -> {
                    if (!Perms.askBattery(this)) {
                        toast("系统没给页面，改用手动路径");
                        Perms.openBatteryList(this);
                    }
                },
                "打开列表", () -> Perms.openBatteryList(this));
    }

    // ============================ 关于 ============================

    private View viewAbout() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("关于"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 10, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = U.col(this);
        head.setGravity(Gravity.CENTER);
        U.pad(head, 0, 18, 0, 10);
        TextView logo = U.tv(this, "◉", 44, U.BRAND, false);
        logo.setGravity(Gravity.CENTER);
        head.addView(logo);
        TextView nm = U.tv(this, "小智 MCP 控制台", 21, U.TXT, true);
        nm.setGravity(Gravity.CENTER);
        U.pad(nm, 0, 8, 0, 0);
        head.addView(nm);
        TextView ver = U.tv(this, "版本 " + Ota.name(this), 13, U.SUB, false);
        ver.setGravity(Gravity.CENTER);
        U.pad(ver, 0, 6, 0, 0);
        head.addView(ver);
        c.addView(head);

        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        g.addView(row("检查更新", "从官方服务端获取新版本", "", v -> checkUpdate()), full());
        g.addView(dividerIn());
        g.addView(row("开发者", "", "竹意飞梦", null), full());
        c.addView(g, marginTop(8));

        TextView desc = U.tv(this,
                "这是一款把手机能力接入小智的个人工具：手机常驻后台，小智就能替你发短信、看短信、打电话、放音乐、发微信、查弹幕。\n\n"
                        + "所有接入点地址与权限都只保存在本机，不上传到任何第三方服务器。", 13, U.SUB, false);
        U.pad(desc, 2, 18, 2, 0);
        c.addView(desc);
        return root;
    }

    // ============================ 拍照识别配置 ============================

    private View viewPhoto() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("拍照识别"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView d = U.tv(this,
                "让小智说「拍张照看看」，这台手机就会真的打开相机拍一张，在本机认出画面里是什么，"
                        + "只把「这是一张……的照片」这样的文字回给小智。照片不会上传。",
                13, U.SUB, false);
        d.setLineSpacing(U.dp(this, 5), 1f);
        c.addView(d);

        c.addView(sectionTitle("拍照设置（点一下开/关）"));
        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));

        boolean bg = Photo.bgAllowed(this);
        g.addView(row("允许后台拍照", bg ? "应用退到后台也能拍；关掉就只在前台能拍"
                        : "关着：只有应用在前台时小智才能拍照",
                bg ? "已开启" : "已关闭",
                v -> { Photo.setBgAllowed(this, !Photo.bgAllowed(this)); render(); }), full());
        g.addView(dividerIn());

        boolean fl = Photo.floatOn(this);
        g.addView(row("取景悬浮窗", fl ? "拍照时右上角开小窗取景，应用内外都能看见"
                        : "关着：拍照时不出取景窗（后台拍也看不到）",
                fl ? "已开启" : "已关闭",
                v -> { Photo.setFloatOn(this, !Photo.floatOn(this)); render(); }), full());
        g.addView(dividerIn());

        g.addView(row("摄像头", "小智可以说「切前置 / 切后置」",
                "front".equals(Photo.facing(this)) ? "前置" : "后置",
                v -> { Photo.switchFacing(this); render(); }), full());
        g.addView(dividerIn());

        boolean sv = Photo.keepAlbum(this);
        g.addView(row("保存到相册", sv ? "每次拍完自动存一份到手机相册"
                        : "默认不存；小智也可以临时说「保存」",
                sv ? "已开启" : "已关闭",
                v -> { Photo.setKeepAlbum(this, !Photo.keepAlbum(this)); render(); }), full());
        c.addView(g, marginTop(6));

        TextView note = U.tv(this,
                "取景悬浮窗用的是系统「显示在其他应用上层」权限：第一次拍照时若提示没权限，"
                        + "到「设置 → 权限设置 → 后台弹出界面」打开即可。"
                        + "拍照还要相机权限；没给的话小智会提示你去开。",
                12, U.DIM, false);
        U.pad(note, 2, 14, 0, 0);
        c.addView(note);

        TextView test = ghostButton("拍照自检", v -> {
            toast("正在拍照，右上角会出现取景窗，几秒后告诉你识别结果");
            new Thread(() -> {
                final String r = Photo.control(this, new JSONObject());
                runOnUiThread(() -> info("拍照自检结果", r));
            }, "photo-test").start();
        });
        c.addView(test, marginTop(16));
        return root;
    }

    // ============================ 一键无障碍配置 ============================

    private View viewAutoInit() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("一键配置"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView d = U.tv(this,
                "自动检测这台手机缺哪些权限，按顺序带你打开。适配小米 / Redmi、华为 / 荣耀、vivo / iQOO、"
                        + "OPPO / 一加、三星、以及原生安卓 / 谷歌系统。"
                        + "系统会弹授权窗口，请点「允许 / 开启」，回到这里状态会自动刷新。",
                13, U.SUB, false);
        d.setLineSpacing(U.dp(this, 5), 1f);
        c.addView(d);

        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        for (Perms.Item it : Perms.items()) {
            boolean ok = it.ok(this);
            g.addView(row(it.name, it.desc, ok ? "已就绪" : "去开启",
                    v -> openPermItem(it)), full());
            g.addView(dividerIn());
        }
        // 去掉最后一条分隔线
        g.removeViewAt(g.getChildCount() - 1);
        c.addView(g, marginTop(12));

        TextView all = bigButton("一键配置所有权限", v -> autoInit());
        c.addView(all, marginTop(18));
        TextView refresh = ghostButton("刷新状态", v -> render());
        c.addView(refresh, marginTop(10));

        TextView note = U.tv(this,
                "说明：安卓不允许应用自己替你打开系统开关，所以「一键配置」是一个接一个打开系统设置页，"
                        + "你在每页点一下允许。无障碍服务要在系统列表里找到「小智控制台·微信自动操作」并打开。",
                12, U.DIM, false);
        U.pad(note, 2, 14, 0, 0);
        c.addView(note);
        return root;
    }

    /** 按顺序把还没开的权限逐项打开；已经开了的跳过。 */
    private void autoInit() {
        int total = 0, missing = 0;
        Perms.Item first = null;
        for (Perms.Item it : Perms.items()) {
            if (it.kind == 4) continue; // 安装时自动给的，不用管
            total++;
            if (!it.ok(this)) { missing++; if (first == null) first = it; }
        }
        if (missing == 0) { toast("所有权限都已开启，不用配置"); return; }
        toast("还差 " + missing + " 项，先打开第一项：" + first.name);
        openPermItem(first);
    }

    private void openPermItem(Perms.Item it) {
        switch (it.kind) {
            case 1: Perms.openA11y(this); break;
            case 2:
                if (!Launch.overlay(this)) requestOverlay();
                break;
            case 3:
                try {
                    if (Build.VERSION.SDK_INT >= 26)
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                } catch (Throwable e) { Perms.openAppDetail(this); }
                break;
            default:
                if (!TextUtils.isEmpty(it.perm)) requestPermissions(new String[]{it.perm}, REQ_PERM);
                break;
        }
    }

    private void requestOverlay() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable e) { Perms.openAppDetail(this); }
    }

    // ============================ 抖音弹幕配置 ============================

    private View viewDanmu() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("直播弹幕"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        c.addView(U.tv(this, "两步设置", 14, 0xFFCBDCFF, true));
        TextView d = U.tv(this,
                "1. 在抖音直播间点「分享」→「复制链接」。\n"
                        + "2. 回到这里点「粘贴分享链接」，应用会自己从整段分享文字里认出房间号并保存。\n"
                        + "也可以直接在下面输入框里手填直播间号。",
                12.5f, U.SUB, false);
        d.setLineSpacing(U.dp(this, 5), 1f);
        U.pad(d, 0, 8, 0, 0);
        c.addView(d);

        final EditText ed = input("粘贴直播间分享链接，例如 https://v.douyin.com/xxxxxx/", true);
        ed.setMinLines(3);
        ed.setGravity(Gravity.TOP);
        String saved = Dy.savedRoom(this);
        if (!TextUtils.isEmpty(saved)) ed.setText(saved);
        LinearLayout.LayoutParams ep = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.setMargins(0, U.dp(this, 12), 0, 0);
        c.addView(ed, ep);

        LinearLayout btns = U.row(this);
        TextView pasteBtn = ghostButton("粘贴分享链接", v -> {
            String t = clipText();
            if (TextUtils.isEmpty(t)) {
                toast("剪贴板里没有文字，请先在抖音里点「分享 → 复制链接」");
                return;
            }
            ed.setText(t);
            ed.setSelection(ed.getText().length());
            parseRoom(ed);
        });
        btns.addView(pasteBtn, U.lpW(1, U.dp(this, 50)));

        TextView parseBtn = bigButton("识别并保存", v -> parseRoom(ed));
        LinearLayout.LayoutParams bp = U.lpW(1, U.dp(this, 50));
        bp.setMargins(U.dp(this, 10), 0, 0, 0);
        btns.addView(parseBtn, bp);
        LinearLayout.LayoutParams btp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btp.setMargins(0, U.dp(this, 14), 0, 0);
        c.addView(btns, btp);

        c.addView(sectionTitle("当前直播间"));
        LinearLayout g = U.col(this);
        g.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        String sr = Dy.savedRoom(this);
        String sn = Dy.savedName(this);
        g.addView(row("直播间",
                TextUtils.isEmpty(sr) ? "还没有设置，先粘贴一条分享链接"
                        : (TextUtils.isEmpty(sn) ? sr : sn),
                TextUtils.isEmpty(sr) ? "未设置" : "已设置", null), full());
        g.addView(dividerIn());
        g.addView(row("读取状态", Dy.isRunning() ? "正在读「" + Dy.roomLabel() + "」的弹幕" : "未开启",
                Dy.isRunning() ? "运行中" : "空闲", null), full());
        c.addView(g, marginTop(6));

        final boolean running = Dy.isRunning();
        TextView toggle = ghostButton(running ? "停止读取弹幕" : "开始读取弹幕", v -> {
            new Thread(() -> {
                JSONObject a = new JSONObject();
                try {
                    a.put("action", running ? "stop" : "start");
                } catch (Exception ignored) {}
                final String r = Dy.control(MainActivity.this, a);
                dyMsg = r;
                runOnUiThread(() -> {
                    if (page == P_DANMU) render();
                });
            }).start();
        });
        LinearLayout.LayoutParams tp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.setMargins(0, U.dp(this, 16), 0, 0);
        c.addView(toggle, tp);

        if (!TextUtils.isEmpty(dyMsg)) {
            TextView msg = U.tv(this, dyMsg, 12, U.SUB, false);
            msg.setBackground(U.stroke(0xFF101A2B, 0xFF1D3557, 12, 1, this));
            msg.setPadding(U.dp(this, 12), U.dp(this, 10), U.dp(this, 12), U.dp(this, 10));
            LinearLayout.LayoutParams mp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mp.setMargins(0, U.dp(this, 12), 0, 0);
            c.addView(msg, mp);
        }

        TextView tip = U.tv(this,
                "要让小智替你念弹幕，还得在「智能体 → 功能配置」里把「直播弹幕」打开。应用挂在后台、没被杀掉时才能一直收弹幕。",
                12, U.DIM, false);
        U.pad(tip, 2, 14, 0, 0);
        c.addView(tip);

        // ---------- 读什么：六类弹幕开关 ----------
        c.addView(sectionTitle("读什么（点一下开/关）"));
        LinearLayout kinds = U.col(this);
        kinds.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        for (int i = 0; i < Dy.KINDS.length; i++) {
            final String k = Dy.KINDS[i];
            final String nm = Dy.KIND_NAMES[i];
            final boolean on = Dy.kindOn(this, k);
            kinds.addView(row(nm, kindHint(k), on ? "已开启" : "不读",
                    v -> { Dy.setKind(MainActivity.this, k, !Dy.kindOn(MainActivity.this, k)); render(); }), full());
            if (i < Dy.KINDS.length - 1) kinds.addView(dividerIn());
        }
        c.addView(kinds, marginTop(6));

        // ---------- 风险词屏蔽 ----------
        c.addView(sectionTitle("风险词屏蔽"));
        LinearLayout safe = U.col(this);
        safe.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        boolean censor = Dy.censorOn(this);
        safe.addView(row("按抖音直播规范替换", "微信→某信、支付宝→某付宝、永久→永某久，念出来更合规",
                censor ? "已开启" : "已关闭",
                v -> { Dy.setCensor(MainActivity.this, !Dy.censorOn(MainActivity.this)); render(); }), full());
        c.addView(safe, marginTop(6));

        final EditText words = input("每行一条：原词=替换词，例如 微信=某信", true);
        words.setMinLines(4);
        words.setGravity(Gravity.TOP);
        words.setText(Dy.savedWords(this));
        LinearLayout.LayoutParams wp = marginTop(10);
        c.addView(words, wp);

        LinearLayout wbtns = U.row(this);
        TextView saveW = ghostButton("保存词表", v -> {
            Dy.saveWords(this, words.getText().toString());
            toast("已保存，小智念弹幕时就会按这个词表替换");
        });
        wbtns.addView(saveW, U.lpW(1, U.dp(this, 48)));
        TextView copyW = ghostButton("复制给 AI 补充词表", v -> {
            copyText(Dy.promptForAi());
            toast("第二套提示词已复制：打开豆包（工作模式）或 DeepSeek（深度思考）粘贴，让它补充更多规则");
        });
        LinearLayout.LayoutParams cwp = U.lpW(1, U.dp(this, 48));
        cwp.setMargins(U.dp(this, 8), 0, 0, 0);
        wbtns.addView(copyW, cwp);
        c.addView(wbtns, marginTop(8));

        // ---------- 第一套：本机把用户口语整理成提示词 ----------
        c.addView(sectionTitle("我的朗读要求"));
        LinearLayout reqBox = U.col(this);
        reqBox.setBackground(U.stroke(U.CARD, U.LINE, 18, 1, this));
        TextView reqHint = U.tv(this,
                "用自己的话说，口语、病句都行。点下面的按钮，本机整理成通顺的提示词，直接复制给小智读。",
                12, U.DIM, false);
        U.pad(reqHint, 12, 12, 0, 0);
        reqBox.addView(reqHint);
        final EditText req = input("例如：不要念微信号，有人问价格就念出来，同一条不要重复念", true);
        req.setMinLines(3);
        req.setGravity(Gravity.TOP);
        req.setText(Dy.savedRequest(this));
        reqBox.addView(req);
        final EditText generated = input("生成好的提示词在这里，可以改，也可以直接复制", true);
        generated.setMinLines(4);
        generated.setGravity(Gravity.TOP);
        TextView genBtn = ghostButton("一键生成提示词（本机整理）", v -> {
            String raw = req.getText().toString();
            String out = Dy.buildLocalPrompt(raw);
            if (out.isEmpty()) { toast("先在上面写几句你的要求"); return; }
            Dy.saveRequest(MainActivity.this, raw);
            generated.setText(out);
            copyText(out);
            toast("已生成并复制，把这段发给小智就行");
        });
        reqBox.addView(genBtn, marginTop(8));
        reqBox.addView(generated, marginTop(8));
        TextView copyGen = ghostButton("复制上面这段提示词", v -> {
            String t = generated.getText().toString();
            if (t.isEmpty()) { toast("先点「一键生成提示词」"); return; }
            copyText(t);
            toast("提示词已复制");
        });
        reqBox.addView(copyGen, marginTop(8));
        c.addView(reqBox, marginTop(6));

        // ---------- 第二套：让 AI 补充更多规则 ----------
        c.addView(sectionTitle("让 AI 补充更多规则"));
        TextView importW = ghostButton("从剪贴板导入 AI 生成的词表", v -> {
            String t = clipText();
            if (TextUtils.isEmpty(t)) { toast("剪贴板里没有文字，请先在豆包/DeepSeek 里复制生成的规则"); return; }
            String rules = Dy.fromAiText(t);
            if (rules.isEmpty()) { toast("没找到「原词=替换词」这样的行，检查 AI 的输出格式"); return; }
            Dy.saveWords(this, rules);
            words.setText(rules);
            toast("已导入 " + rules.split("\\r?\\n").length + " 条规则");
        });
        c.addView(importW, marginTop(6));

        TextView note = U.tv(this,
                "两套提示词别弄混：①「一键生成提示词」是把你写的要求在本机整理通顺，直接给小智读；"
                        + "②上面词表区的「复制给 AI 补充词表」是发给豆包（工作模式）或 DeepSeek（深度思考），"
                        + "让它按抖音规范多写几条替换规则，再点这里的导入。",
                12, U.DIM, false);
        U.pad(note, 2, 12, 0, 0);
        c.addView(note);
        return root;
    }

    private String kindHint(String k) {
        switch (k) {
            case "chat": return "观众发的文字弹幕";
            case "welcome": return "有人进入直播间";
            case "gift": return "打赏、送礼物";
            case "like": return "点赞";
            case "share": return "分享直播间";
            default: return "其他系统消息";
        }
    }

    private void copyText(String s) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("提示词", s));
        } catch (Throwable ignored) {}
    }

    /** 读剪贴板里的文字（抖音分享出来的那一整段）。 */
    private String clipText() {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null) return "";
            if (cm.getPrimaryClip().getItemCount() <= 0) return "";
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            return cs == null ? "" : cs.toString().trim();
        } catch (Throwable e) {
            return "";
        }
    }

    /** 从输入框内容里认出直播间号，校验后保存。 */
    private void parseRoom(final EditText ed) {
        final String raw = ed.getText().toString().trim();
        if (TextUtils.isEmpty(raw)) {
            toast("先把直播间的分享链接粘进来");
            return;
        }
        toast("正在识别…");
        new Thread(() -> {
            String rid = Dy.resolveId(raw);
            if (rid == null) {
                runOnUiThread(() -> toast("没认出直播间号，换一条分享链接试试"));
                return;
            }
            Dy.Room r = Dy.inspect(rid);
            if (!r.ok) {
                runOnUiThread(() -> toast(r.text));
                return;
            }
            Dy.saveRoom(MainActivity.this, r.rid, r.text);
            dyMsg = "已保存：" + r.text;
            runOnUiThread(() -> {
                if (page == P_DANMU) render();
            });
        }).start();
    }

    // ============================ MCP 接口说明 ============================

    private View viewTools() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("MCP 接口说明"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 26);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView lead = U.tv(this,
                "MCP 是手机和小智之间的约定。连接成功后，小智先拿到一份接口清单——就是下面这些中文名字和一句话说明，"
                        + "再按你说的话挑一个来调用，手机执行完把结果回给小智，由小智念给你听。\n\n"
                        + "你只需要在智能体的「功能配置」里决定哪些接口对它开放；关掉的接口它看不见，也调不到。",
                13, U.SUB, false);
        lead.setLineSpacing(U.dp(this, 5), 1f);
        c.addView(lead);

        JSONArray all = Tools.catalog();
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t == null) continue;
            String name = t.optString("name");
            String desc = t.optString("description");
            String key = Tools.keyOfName(name);
            Store.Feat f = Store.feat(key);

            LinearLayout card = U.col(this);
            card.setBackground(U.stroke(U.CARD, U.LINE, 16, 1, this));
            U.pad(card, 16, 14, 16, 14);
            LinearLayout head = U.row(this);
            head.addView(U.tv(this, name, 16, 0xFF9DC0FF, true), U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (f != null && !name.equals(f.name)) head.addView(U.tv(this, "→ " + f.name, 11, U.DIM, false));
            card.addView(head);
            TextView dd = U.tv(this, desc, 12.5f, U.SUB, false);
            dd.setLineSpacing(U.dp(this, 4), 1f);
            U.pad(dd, 0, 6, 0, 0);
            card.addView(dd);
            LinearLayout.LayoutParams cp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.setMargins(0, U.dp(this, 10), 0, 0);
            c.addView(card, cp);
        }

        TextView tip = U.tv(this, "接口名用中文，是为了让小智听懂你在说什么；括号里的英文旧名也仍然能用，老配置不用改。",
                11.5f, U.DIM, false);
        U.pad(tip, 2, 16, 0, 0);
        c.addView(tip);
        return root;
    }

    /** 应用风格的双按钮弹窗（比系统默认弹窗更统一，读屏也能念清楚）。 */
    private void sheet(String title, String msg, String okText, final Runnable ok,
                       String cancelText, final Runnable cancel) {
        LinearLayout c = U.col(this);
        c.setBackgroundColor(U.BG);
        U.pad(c, 22, 20, 22, 16);
        c.addView(U.tv(this, title, 18, U.TXT, true));

        TextView body = U.tv(this, msg, 13, U.SUB, false);
        body.setLineSpacing(U.dp(this, 5), 1f);
        // 更新说明可能很长：正文放进可滚动的区域，最多占半屏，免得按钮被顶出屏幕
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        sv.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        int wpx = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f) - U.dp(this, 44);
        sv.measure(View.MeasureSpec.makeMeasureSpec(Math.max(wpx, U.dp(this, 200)),
                        View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.48f);
        int h = Math.min(sv.getMeasuredHeight() + U.dp(this, 2), maxH);
        LinearLayout.LayoutParams bp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(h, U.dp(this, 24)));
        bp.setMargins(0, U.dp(this, 12), 0, 0);
        c.addView(sv, bp);

        final Dialog dlg = new Dialog(this);
        LinearLayout btns = U.row(this);

        TextView no = U.tv(this, cancelText, 15, U.SUB, false);
        no.setGravity(Gravity.CENTER);
        no.setBackground(U.stroke(U.CARD2, U.LINE, 14, 1, this));
        no.setPadding(0, U.dp(this, 13), 0, U.dp(this, 13));
        no.setOnClickListener(v -> {
            dlg.dismiss();
            if (cancel != null) cancel.run();
        });
        btns.addView(no, U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView yes = U.tv(this, okText, 15, Color.WHITE, true);
        yes.setGravity(Gravity.CENTER);
        yes.setBackground(U.grad(U.BRAND, U.BRAND2, 14, this));
        yes.setPadding(0, U.dp(this, 13), 0, U.dp(this, 13));
        yes.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            dlg.dismiss();
            if (ok != null) ok.run();
        });
        LinearLayout.LayoutParams yp = U.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        yp.setMargins(U.dp(this, 10), 0, 0, 0);
        btns.addView(yes, yp);

        LinearLayout.LayoutParams rp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.setMargins(0, U.dp(this, 20), 0, 0);
        c.addView(btns, rp);

        dlg.setContentView(c);
        dlg.setCancelable(true);
        dlg.show();
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(U.bg(U.BG, 20, this));
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.55f);
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private boolean updateShown = false;

    /** 只有一段说明、只需确认的弹窗（读屏下比长 toast 清楚）。 */
    private void info(String title, String msg) {
        LinearLayout c = U.col(this);
        c.setBackgroundColor(U.BG);
        U.pad(c, 22, 20, 22, 16);
        c.addView(U.tv(this, title, 18, U.TXT, true));

        TextView body = U.tv(this, msg, 13, U.SUB, false);
        body.setLineSpacing(U.dp(this, 5), 1f);
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        sv.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams bp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.setMargins(0, U.dp(this, 12), 0, 0);
        c.addView(sv, bp);

        final Dialog dlg = new Dialog(this);
        TextView ok = U.tv(this, "知道了", 15, Color.WHITE, true);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(U.grad(U.BRAND, U.BRAND2, 14, this));
        ok.setPadding(0, U.dp(this, 13), 0, U.dp(this, 13));
        ok.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams op = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        op.setMargins(0, U.dp(this, 20), 0, 0);
        c.addView(ok, op);

        dlg.setContentView(c);
        dlg.setCancelable(true);
        dlg.show();
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(U.bg(U.BG, 20, this));
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.55f);
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** 启动时自动查版本，有新版直接弹窗；被「稍后」过的版本不再自动打扰。 */
    private void autoUpdate() {
        if (!agreed()) return;
        Ota.check(this, (hasNew, name, notes, code, err) -> runOnUiThread(() -> {
            if (err != null || !hasNew || updateShown) return;
            if (code <= sp().getInt("skip_code", 0)) return;
            showUpdate(name, notes, code);
        }));
    }

    private void showUpdate(String name, String notes, final int code) {
        if (isFinishing()) return;
        updateShown = true;
        sheet("发现新版本 " + name,
                (TextUtils.isEmpty(notes) ? "修复问题、提升稳定性，建议更新。" : notes)
                        + "\n\n当前 " + Ota.name(this) + "，更新不会动你的接入点和权限设置。",
                "立即更新", this::downloadUpdate,
                "稍后", () -> {
                    sp().edit().putInt("skip_code", code).apply();
                    toast("已跳过这个版本，以后可在「关于」里手动检查");
                });
    }

    private void checkUpdate() {
        toast("正在检查更新…");
        Ota.check(this, (hasNew, name, notes, code, err) -> runOnUiThread(() -> {
            if (err != null) {
                toast("检查失败：" + err);
                return;
            }
            if (!hasNew) {
                toast("已经是最新版本 " + Ota.name(this));
                return;
            }
            updateShown = false;
            showUpdate(name, notes, code);
        }));
    }

    /** 带进度窗的下载。下载完直接拉起安装界面。 */
    private void downloadUpdate() {
        LinearLayout c = U.col(this);
        c.setBackgroundColor(U.BG);
        U.pad(c, 22, 20, 22, 20);
        c.addView(U.tv(this, "正在下载新版本…", 17, U.TXT, true));
        TextView t = U.tv(this, "下载完会自动打开安装界面。若系统问「是否允许安装未知应用」，选允许即可。", 12.5f, U.SUB, false);
        t.setLineSpacing(U.dp(this, 4), 1f);
        U.pad(t, 0, 10, 0, 16);
        c.addView(t);
        android.widget.ProgressBar pb = new android.widget.ProgressBar(this);
        pb.setIndeterminate(true);
        c.addView(pb, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 4)));

        final Dialog dlg = new Dialog(this);
        dlg.setContentView(c);
        dlg.setCancelable(false);
        dlg.show();
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(U.bg(U.BG, 20, this));
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        Ota.download(this, (f, e) -> runOnUiThread(() -> {
            try { dlg.dismiss(); } catch (Throwable ignored) {}
            if (f == null) {
                toast("下载失败：" + e + "，请检查网络后重试");
                return;
            }
            toast("下载完成，正在打开安装界面");
            Ota.install(this, f);
        }));
    }

    // ============================ 协议 ============================

    private static final String DOC_USER =
            "小智 MCP 控制台 · 用户协议\n\n"
            + "一、这是什么\n"
            + "本应用是一个个人自用工具，把手机的通话、短信、联系人、媒体播放与无障碍操作能力，接入到你自己的小智 MCP 接入点，让你对着小智说话就能操作自己的手机。\n\n"
            + "二、接入点保管与泄露处置\n"
            + "接入点地址（含访问令牌）系控制本设备之关键凭证，用户应妥善保管，不得转发、截图或以其他方式对外披露。若发现接入点发生泄露或疑似被他人获取，请勿惊慌，按以下流程处置即可：\n"
            + "1. 打开本应用，点开已配置的那个智能体，滑到最下方，点击红色的「删除智能体」按钮并确认。删除后该智能体即被移除，此后他人即使持有原接入点，也无法再控制本应用的 MCP 能力。\n"
            + "2. 随后打开小智官网的智能体页面，点开对应智能体的配置，选择「扩展」。\n"
            + "3. 拉到最下方，展开「自定义 MCP 接入点」，点击「刷新 MCP 接入点」。\n"
            + "4. 将刷新后得到的 MCP 接入点填入本应用，即可新建一个应用内智能体，恢复使用。\n"
            + "用户知悉：接入点一旦被他人取得，持有人可通过小智对本设备下达指令，进而读取短信、通话记录、通讯录及微信消息等信息。若用户在知悉上述风险后仍不按流程处置，由此可能产生的手机消息泄露等风险与后果由用户自行承担。\n\n"
            + "三、使用边界\n"
            + "请只在你自己的手机上使用，并只对自己授权的设备开放。不得用于骚扰他人、批量发送短信、诈骗或其他违法用途。由此产生的后果由使用者承担。\n\n"
            + "四、能力依赖系统与第三方\n"
            + "短信、通话等功能依赖系统权限；微信自动发送依赖无障碍服务，界面变动时可能失效；直播弹幕来自抖音公开接口，可能因对方调整而变化或中断。\n\n"
            + "五、免责\n"
            + "本应用按现状提供，不对因系统限制、网络中断、第三方服务调整造成的功能不可用承担责任。\n\n"
            + "开发者：竹意飞梦";

    private static final String DOC_PRIVACY =
            "小智 MCP 控制台 · 隐私政策\n\n"
            + "一、我们收集什么\n"
            + "本应用不设账号、不做用户画像，也不收集你的姓名、位置或通讯录内容用于传输。必要的运行数据只有：你填入的 MCP 接入点地址、每个智能体的功能开关、以及最近若干条连接日志。\n\n"
            + "二、数据存在哪里\n"
            + "以上数据只保存在你手机本机的应用存储中，不会上传到开发者服务器。卸载应用即一并删除。\n\n"
            + "三、什么会离开手机\n"
            + "1. 与小智官方服务器之间：只传输 MCP 协议报文，包括小智的调用请求和你手机执行后的结果文本。\n"
            + "2. 联网搜索：把你问的关键词发送给必应（Bing）搜索。\n"
            + "3. 读取直播弹幕：向抖音请求公开的直播间信息与弹幕。\n"
            + "4. 检查更新：向本应用的服务端请求版本号。\n"
            + "5. 用户体验改进计划（默认关闭）：仅当你主动开启该开关，并在你提交反馈或系统检测到异常时，才会向服务端发送诊断日志。你可在「设置 → 用户体验改进计划」随时关闭。\n"
            + "除上述之外，不会把你的短信、通话记录、联系人内容发送给任何第三方。\n\n"
            + "四、反馈与脱敏\n"
            + "你在意见反馈里填写的文字、附加的日志和截图，会在发送前于本机脱敏：接入点、手机号、身份证、银行卡、邮箱、微信号等自动打码；截图通过本机文字识别把敏感区域涂抹后再上传。服务端收到后再次脱敏并加密存储。你提交前可逐项勾选要发送的内容。\n\n"
            + "五、权限用途\n"
            + "短信：按你的指令发送与朗读最近短信；通话：拨号与查看通话记录；通讯录：按姓名找号码；相机：仅用于开关手电筒；通知：显示后台运行状态；无障碍：仅在你要求发微信时操作界面。\n\n"
            + "六、你的控制权\n"
            + "你可以随时在功能配置里关闭任意能力，或关闭用户体验改进计划，或在系统设置里撤回权限；也可以直接卸载应用，所有本机数据随之清除。如需删除你提交过的反馈，可通过应用内反馈渠道联系开发者。\n\n"
            + "开发者：竹意飞梦";

    private View viewDoc() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        root.addView(topBar("privacy".equals(arg) ? "隐私政策" : "用户协议"));
        ScrollView sc = new ScrollView(this);
        LinearLayout c = U.col(this);
        U.pad(c, 20, 6, 20, 30);
        TextView t = U.tv(this, "privacy".equals(arg) ? DOC_PRIVACY : DOC_USER, 14, 0xFFD7DEEE, false);
        t.setLineSpacing(U.dp(this, 6), 1f);
        c.addView(t);
        sc.addView(c, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    /**
     * 首次使用前的协议门禁：占满整屏，不是弹窗，所以没法点外面关掉、也没法返回绕过。
     * 唯一出口是点「同意并继续」；点「不同意」直接退出应用。
     */
    private View viewGate() {
        LinearLayout root = U.col(this);
        root.setBackgroundColor(U.BG);
        U.pad(root, 22, 22, 22, 20);

        // 标题区不允许被滚动带走，让「同意」始终看得见
        root.addView(U.tv(this, "用户协议与隐私政策", 22, U.TXT, true));
        TextView lead = U.tv(this, "开始使用前，请先读一读下面的摘要，再决定是否同意。", 13, U.SUB, false);
        U.pad(lead, 0, 8, 0, 0);
        root.addView(lead);

        ScrollView sv = new ScrollView(this);
        LinearLayout inner = U.col(this);
        U.pad(inner, 0, 12, 0, 8);

        inner.addView(U.tv(this, "用户协议（摘要）", 14, 0xFFCBDCFF, true));
        TextView u = U.tv(this,
                "本应用只是把你这台手机的通话、短信、联系人、音乐与微信操作能力，接入你自己填写的 MCP 接入点，所有指令都由你发起。"
                        + "接入点地址（含访问令牌）系控制本设备之关键凭证，请妥善保管；若发生泄露请勿惊慌，在本应用内删除该智能体，再到小智官网对应智能体的「扩展」中刷新 MCP 接入点并回填新建即可，详见完整用户协议。"
                        + "请勿用于骚扰他人、批量短信、诈骗等违法用途；短信、微信、弹幕等功能依赖系统权限与第三方服务，可能变动或中断。",
                13, U.SUB, false);
        u.setLineSpacing(U.dp(this, 5), 1f);
        LinearLayout.LayoutParams up = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        up.setMargins(0, U.dp(this, 8), 0, 0);
        inner.addView(u, up);
        inner.addView(docLink("查看完整用户协议", "user"));

        LinearLayout.LayoutParams sp2 = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp2.setMargins(0, U.dp(this, 18), 0, 0);
        inner.addView(U.tv(this, "隐私政策（摘要）", 14, 0xFFCBDCFF, true), sp2);

        TextView p = U.tv(this,
                "本应用没有账号体系，不收集你的个人信息，也不向开发者服务器上传任何内容。"
                        + "短信、通话记录、联系人只在你下达指令时读取并回传给自己的设备；接入点地址、权限开关等配置只保存在本机。"
                        + "你可以随时在系统设置里撤回权限，或直接卸载应用清除全部本机数据。",
                13, U.SUB, false);
        p.setLineSpacing(U.dp(this, 5), 1f);
        LinearLayout.LayoutParams pp = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.setMargins(0, U.dp(this, 8), 0, 0);
        inner.addView(p, pp);
        inner.addView(docLink("查看完整隐私政策", "privacy"));

        sv.addView(inner, U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, U.lpV(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView note = U.tv(this, "点「同意并继续」表示你已阅读并同意上述两份协议；点「不同意」将退出应用。",
                11.5f, U.DIM, false);
        U.pad(note, 0, 12, 0, 0);
        root.addView(note);

        TextView ok = bigButton("同意并继续", v -> {
            sp().edit().putBoolean("agree_v2", true).apply();
            stack.clear();
            page = P_AGENTS;
            arg = "";
            render();
            askNotifyOnce();
            autoUpdate();
            toast("欢迎使用");
        });
        LinearLayout.LayoutParams op = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, U.dp(this, 52));
        op.setMargins(0, U.dp(this, 14), 0, 0);
        root.addView(ok, op);

        TextView no = ghostButton("不同意", v -> finishAffinity());
        LinearLayout.LayoutParams np = U.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        np.setMargins(0, U.dp(this, 10), 0, 0);
        root.addView(no, np);
        no.setContentDescription("不同意并退出应用");
        return root;
    }

    /** 门禁里的「查看完整协议」：进详情页，返回必定回到门禁本身。 */
    private TextView docLink(String text, final String doc) {
        TextView t = U.tv(this, text + "  ›", 14, U.BRAND, false);
        U.pad(t, 0, 10, 0, 2);
        t.setOnClickListener(v -> {
            stack.clear();
            stack.push(new Object[]{P_GATE, ""});
            page = P_DOC;
            arg = doc;
            render();
            U.fadeIn(pageHost);
        });
        t.setContentDescription(text);
        return t;
    }

    // ============================ 状态回调 ============================

    @Override
    public void onState(String agentId, int st, String msg) {
        if (page == P_AGENTS || (page == P_DETAIL && agentId.equals(arg))) {
            render();
        }
        Ctl.updateNote(this, Store.load(this));
    }

    @Override
    public void onLog(String agentId, String line) {
        if (page == P_DETAIL && agentId.equals(arg) && logView != null) {
            logView.setText(logView.getText() + "\n" + line);
        }
    }
}
