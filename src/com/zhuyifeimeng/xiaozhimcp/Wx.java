package com.zhuyifeimeng.xiaozhimcp;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 微信自动发消息（无障碍）。
 *
 * 这一版按真机上实际会遇到的坑重写过，几个关键点记在这里，免得以后再踩：
 *
 * 1. 微信大部分控件对 ACTION_CLICK 不响应（返回 true 但界面不动）。所以一律先用
 *    dispatchGesture 在控件中心做一次"真手指点击"，不行再退回 ACTION_CLICK。
 *    前提是无障碍配置里必须写 android:canPerformGestures="true"，否则手势一律失败。
 * 2. 搜到人点进去，落到的是「详细资料」页，不是聊天页，还得再点一下「发消息」。
 *    老版本没处理这步，会一直卡在"等会话"，表现就是永远发不出去。
 * 3. 每一步都不相信"点击成功"，只认屏幕上的证据：搜索页要看到顶部输入框、
 *    会话页要看到底部输入框。点击没生效就再点，直到超时，绝不假装成功。
 * 4. 节点树实在拿不到联系人时，用打包在应用内的离线 OCR 截图找字再按坐标点。
 */
public class Wx extends AccessibilityService {

    public static final int OK = 1;
    public static final int OK_UNSURE = 2;
    public static final int NO_MATCH = 3;
    public static final int AMBIGUOUS = 4;
    public static final int BLOCKED = 5;
    public static final int TIMEOUT = 6;
    public static final int WRONG_CHAT = 7;
    public static final int NOT_FRIEND = 8;

    private static volatile Wx I;
    private static final Object LOCK = new Object();
    /** 微信的输入框不接受无障碍「粘贴」动作，试一次不成就别再每次白扫节点树（实测省 3 秒）。 */
    private static volatile boolean nodePasteDead = false;
    /** 微信的输入框也不接受无障碍「长按」动作（实测下发失败），记住后直接用手势长按，不再白扫树。 */
    private static volatile boolean nodeLongDead = false;
    /** 单次扫描已看过的节点数，防止在超大的节点树里磨时间。 */
    private int nodeSeen = 0;

    /**
     * 防「疯狂连发」：小智只要没拿到确定结果就会自己再喊一次发送，
     * 而每次喊都完整跑一遍流程，就会在同一个聊天里刷出一串重复消息。
     * 这里做两道闸：
     *   1. 同一时刻只允许一个发送任务，后来的直接返回「正在发」，不排队、不重跑；
     *   2. 同一个人 + 同一条内容，30 秒内只真发一次（结果落盘，进程重启也算数）。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean BUSY =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long DEDUP_MS = 30_000L;
    private static final String SP = "wx_send";
    private static final String K_SIG = "sig", K_AT = "at";
    /** preOpen 返回「需要先问用户用哪个微信」时用的前缀，调用方据此改判为 AMBIGUOUS。 */
    private static final String ASK = "@@ASK_WX@@";
    /** 这台机器上检测到过几个微信（1=只有本体，>1=有分身）、什么时候检测到的。 */
    private static final String K_CLONE = "clone_n", K_CLONE_AT = "clone_at";
    /** 分身记录的有效期：超过这个时间当作没测过，重新现场探一次。 */
    private static final long CLONE_TTL = 7 * 24 * 3600 * 1000L;

    private final Handler h = new Handler(Looper.getMainLooper());
    private volatile Job job;

    /** 微信最近一次页面切换的 Activity 类名（聊天页 ...ChattingUI / 首页 ...LauncherUI）。 */
    private volatile String curCls = "";
    /** 点开联系人那一下看到的聊天页是不是语音模式（底部是「按住 说话」）。 */
    private boolean lastChatVoice;
    /** 最近一次语音切换失败时，底部节点的诊断快照（供失败提示带回，便于定位真机差异）。 */
    private String voiceDiag = "";
    /** 刚才点开的联系人名，用来判断会话页标题。 */
    private String lastTapContact;

    @Override
    public void onServiceConnected() {
        I = this;
        // 有些 ROM 不认 xml 里的 flags，这里再补一次，确保能拿到完整节点树
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                setServiceInfo(info);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        I = null;
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        I = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
            CharSequence p = event.getPackageName();
            if (p == null || !p.toString().startsWith("com.tencent.mm")) return;
            CharSequence c = event.getClassName();
            if (c != null) curCls = c.toString();
        } catch (Throwable ignored) {}
    }

    /**
     * 微信当前停在聊天页（Activity 是 ...chatting.ChattingUI）。
     * 这个判据比识别屏幕文字可靠得多：结果页顶部也有联系人名字，容易误判（真机踩过）。
     */
    private boolean isChatActivity() {
        String c = curCls;
        return c != null && (c.contains("ChattingUI") || c.contains("chatting."));
    }

    @Override
    public void onInterrupt() {}

    public static boolean ready() {
        return I != null;
    }

    /** 给 OCR、截图这类需要无障碍能力的模块用。 */
    public static Wx instance() {
        return I;
    }

    // ============================ 结果 ============================

    public static class Result {
        public final int code;
        public final String text;

        Result(int code, String text) {
            this.code = code;
            this.text = text;
        }
    }

    /** 一个微信（含分身）：包名、入口 Activity、桌面显示名。 */
    public static class Variant {
        public final String pkg, activity, label;

        Variant(String pkg, String activity, String label) {
            this.pkg = pkg;
            this.activity = activity;
            this.label = label;
        }
    }

    // ============================ 微信本体 / 分身识别 ============================

    private static boolean isWxPkg(String pkg) {
        if (TextUtils.isEmpty(pkg)) return false;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.equals("com.tencent.mm") || p.startsWith("com.tencent.mm.");
    }

    /** 名字里带「微信」但不是微信本体的应用，别当成分身。 */
    private static boolean otherApp(String label) {
        if (label == null) return true;
        String[] no = {"企业微信", "微信读书", "微信输入法", "微信电话本", "微信听书", "微信支付",
                "WeCom", "WeChat Work", "微信公众平台", "微信键盘"};
        for (String s : no) if (label.contains(s)) return true;
        return false;
    }

    /**
     * 这台机器上的微信与微信分身。
     * 分身有两种存在方式：一种是系统分身空间里的同包名应用（普通方式看不到，得靠用户说名字让安装）；
     * 另一种是独立包名的分身应用（双开助手之类），这种能从桌面图标里扫到。
     */
    /** 扫出来的结果缓存 60 秒：发一条消息前后会问好几次「有几个微信」，不能每次都重扫。 */
    private static volatile List<Variant> vCache = null;
    private static volatile long vCacheAt = 0L;
    private static final long V_TTL = 60000L;

    /** 装/卸微信、或怀疑结果过期时，让下一次 variants() 重新扫一遍。 */
    public static void dropVariants() {
        vCache = null;
        vCacheAt = 0L;
    }

    /**
     * 包名像不像微信 / 分身。这一步只看字符串，不读应用名字。
     * 这台手机的桌面启动项有 300 多个，以前对每一个都 loadLabel（一次跨进程调用 + 读资源），
     * 一次扫描要 3~8 秒，而一轮发消息里会调用好几次 —— 这就是「小智一直在处理、干等 20 秒」的主因。
     */
    private static boolean maybeWxPkg(String pkg) {
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.contains("wechat") || p.contains("tencent") || p.startsWith("com.tencent")
                || p.contains("wx") || p.contains("clone") || p.contains("dual")
                || p.contains("parallel") || p.contains("double") || p.contains("multi")
                || p.contains("appclone") || p.contains("weixin");
    }

    public static List<Variant> variants(Context c) {
        List<Variant> hit = vCache;
        if (hit != null && System.currentTimeMillis() - vCacheAt < V_TTL) return hit;
        long t0 = SystemClock.uptimeMillis();
        List<Variant> out = scanVariants(c);
        vCache = out;
        vCacheAt = System.currentTimeMillis();
        long cost = SystemClock.uptimeMillis() - t0;
        if (cost > 300) W("WXTEST", "扫微信耗时 " + cost + "ms，找到 " + out.size() + " 个");
        return out;
    }

    private static List<Variant> scanVariants(Context c) {
        List<Variant> out = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        PackageManager pm = c.getPackageManager();
        int labels = 0;
        try {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(q, 0);
            for (ResolveInfo ri : ris) {
                if (ri == null || ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                boolean wxPkg = isWxPkg(pkg);
                // 先按包名筛掉绝大多数图标，只有看着像微信/分身的才去读名字
                if (!wxPkg && !maybeWxPkg(pkg)) continue;
                String label;
                try {
                    label = String.valueOf(ri.loadLabel(pm));
                    labels++;
                } catch (Throwable e) {
                    label = pkg;
                }
                boolean hit = wxPkg || (label.contains("微信") && !otherApp(label));
                if (!hit) continue;
                if (!seen.add(pkg)) continue;
                out.add(new Variant(pkg, ri.activityInfo.name, TextUtils.isEmpty(label) ? pkg : label));
            }
        } catch (Throwable ignored) {}
        // 兜底：装了微信但扫不到桌面入口
        if (!seen.contains("com.tencent.mm")) {
            try {
                Intent i = pm.getLaunchIntentForPackage("com.tencent.mm");
                if (i != null) {
                    seen.add("com.tencent.mm");
                    String label = "微信";
                    try {
                        label = String.valueOf(pm.getApplicationLabel(
                                pm.getApplicationInfo("com.tencent.mm", 0)));
                    } catch (Throwable ignored) {}
                    out.add(0, new Variant("com.tencent.mm", i.getComponent().getClassName(), label));
                }
            } catch (Throwable ignored) {}
        }
        // 微信本体排第一，分身跟在后面
        List<Variant> sorted = new ArrayList<>();
        for (Variant v : out) if (v.pkg.equals("com.tencent.mm")) sorted.add(v);
        for (Variant v : out) if (!v.pkg.equals("com.tencent.mm")) sorted.add(v);
        return sorted;
    }

    /** 中文数字与序号。用户会说「第一个微信」「微信2」「微信二」。 */
    private static int indexOf(String s) {
        if (TextUtils.isEmpty(s)) return -1;
        String t = s.replace(" ", "").replace("第", "").replace("个", "");
        String[] cn = {"一", "二", "三", "四", "五", "六"};
        for (int i = 0; i < cn.length; i++) if (t.contains(cn[i])) return i;
        for (int i = 1; i <= 9; i++) if (t.contains(String.valueOf(i))) return i - 1;
        return -1;
    }

    /** 「微信」这类不加编号的叫法：只有一个微信时直接用它。 */
    private static boolean plainWx(String s) {
        if (TextUtils.isEmpty(s)) return true;
        String t = s.replace(" ", "");
        return t.equals("微信") || t.equals("打开微信") || t.equals("微信app") || t.equalsIgnoreCase("wechat");
    }

    /**
     * 把用户/小智的说法换算成系统分身选择器里的第几项（0 起）。
     * 华为这类系统在选择器里两个都叫「微信」，只能按左右顺序当编号：
     * 第一个是原微信，第二个是分身。用户口语里的「分身」「原微信」都得能对上。
     */
    public static int chooserIndex(String which) {
        if (TextUtils.isEmpty(which)) return -1;
        String t = which.replace(" ", "").trim();
        if (t.contains("分身") || t.contains("第二个") || t.contains("二号")) return 1;
        if (t.contains("本体") || t.contains("原微信") || t.contains("主微信")
                || t.contains("原来的") || t.contains("第一个") || t.contains("一号")) return 0;
        int i = indexOf(t);
        return i;
    }

    /**
     * 有多个微信、又没说用哪个时，返回给大模型的原话：
     * 它要照这个问用户，拿到答复带上 which 再调一次。
     */
    public static String askText(int n) {
        int cnt = n < 2 ? 2 : n;
        StringBuilder sb = new StringBuilder();
        // 这段是给小智念给用户听的，越短越好：多一个字，语音播报就多占一点时间，
        // 用户还要等播完才能答，一轮询问就多好几秒。
        sb.append("手机上有 ").append(cnt).append(" 个微信，要先问用户用哪个。\n");
        sb.append("请直接问：「用微信，还是用微信分身？」\n");
        sb.append("用户答完，带上 which 再调一次本接口：说「微信」就填 微信1，说「分身」就填 微信2。\n");
        sb.append("（只有 1 个微信的手机不会走到这一步。）");
        return sb.toString();
    }

    /** 上次现场探到的微信个数（0=没探过或已过期）。 */
    public static int cloneCount(Context c) {
        try {
            android.content.SharedPreferences p =
                    c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
            int n = p.getInt(K_CLONE, 0);
            long at = p.getLong(K_CLONE_AT, 0L);
            if (n <= 1 || at <= 0L) return 0;
            if (System.currentTimeMillis() - at > CLONE_TTL) return 0;
            return n;
        } catch (Throwable e) {
            return 0;
        }
    }

    public static void setCloneCount(Context c, int n) {
        try {
            android.content.SharedPreferences p =
                    c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
            p.edit().putInt(K_CLONE, Math.max(1, n))
                    .putLong(K_CLONE_AT, System.currentTimeMillis()).commit();
        } catch (Throwable ignored) {}
    }

    /** 按用户/小智给的说法挑一个微信；挑不出来返回 null。 */
    public static Variant pick(Context c, String which) {
        List<Variant> vs = variants(c);
        if (vs.isEmpty() || TextUtils.isEmpty(which)) return null;
        String w = which.trim();
        String lw = w.toLowerCase(Locale.ROOT);
        // 明确说要哪个微信：编号优先
        if (lw.contains("微信") || lw.matches(".*\\d.*") || lw.contains("分身")) {
            int idx = indexOf(w);
            if (idx >= 0 && idx < vs.size()) return vs.get(idx);
        }
        for (Variant v : vs) {
            if (v.pkg.equalsIgnoreCase(w) || v.label.equalsIgnoreCase(w)) return v;
        }
        for (Variant v : vs) {
            if (v.label.contains(w) || w.contains(v.label)) return v;
        }
        return null;
    }

    /** 给大模型原样念给用户听的分身清单。 */
    private static String ambiguousText(List<Variant> vs) {
        StringBuilder sb = new StringBuilder();
        sb.append("这台手机上有 ").append(vs.size()).append(" 个微信，需要先问用户用哪一个：\n");
        for (int i = 0; i < vs.size(); i++) {
            Variant v = vs.get(i);
            sb.append("微信").append(i + 1).append("：").append(v.label)
              .append("（").append(v.pkg).append("）\n");
        }
        sb.append("请把这几个念给用户听，问他用哪个；他回答后，把 which 填成「微信1」或「微信2」"
                + "（也可以直接填应用名）再调用一次本接口。用户说的是「第一个微信」「微信二」这类说法时，"
                + "按上面的顺序换算即可。");
        return sb.toString();
    }

    private static String notFoundText(List<Variant> vs, String which) {
        StringBuilder sb = new StringBuilder();
        sb.append("这台手机上只检测到 1 个微信：「").append(vs.get(0).label).append("」，没找到名叫「")
          .append(which).append("」的微信。");
        sb.append("如果用户的微信分身是系统分身空间里的那个，普通应用扫不到它的名字，");
        sb.append("请让用户看一下桌面，那个图标叫什么就直接说那个名字（例如「微信分身」），我按名字再找一次。");
        return sb.toString();
    }

    /** 给应用内界面看的一句话状态。 */
    public static String summary(Context c) {
        List<Variant> vs = variants(c);
        if (vs.isEmpty()) return "没检测到微信；如果它装在分身空间里，会扫不到，按桌面图标名告诉小智即可";
        if (vs.size() == 1) return "只检测到 1 个微信：" + vs.get(0).label;
        StringBuilder sb = new StringBuilder("检测到 " + vs.size() + " 个微信：");
        for (int i = 0; i < vs.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append("微信").append(i + 1).append("「").append(vs.get(i).label).append("」");
        }
        sb.append("。发消息前小智会先问用哪个。");
        return sb.toString();
    }

    // ============================ 打开微信（含分身） ============================

    /** 打开微信；有分身时按 which 选，没指定又有多个就返回清单让用户选。 */
    public static String open(Context c, String which) {
        List<Variant> vs = variants(c);
        if (vs.isEmpty()) return "这台手机没装微信。";
        boolean unspecified = TextUtils.isEmpty(which) || plainWx(which);
        Variant v = unspecified ? null : pick(c, which);
        if (v == null) {
            if (vs.size() > 1) return ambiguousText(vs);
            if (!unspecified) return notFoundText(vs, which);
            v = vs.get(0);
        }
        if (unspecified) {
            int known = cloneCount(c);
            if (known > 1) return askText(known);
        }
        // 已经在前台、而且这台机器没有分身：不用再拉一次，直接回话（省掉一次启动）
        Wx cur = I;
        boolean clone = hasClone(c);
        if (cur != null && cur.wxFront() && !clone) {
            W("WXTEST", "微信已在前台且没有分身 → 不重复启动");
            return "已经在这台手机上打开「" + v.label + "」。";
        }
        if (!launch(c, v)) {
            return "没能把「" + v.label + "」拉到前台：系统拦住了后台启动界面。"
                    + "请让用户在「小智MCP控制台」→ 设置 → 后台保活 里打开「后台弹出界面」，再说一次。";
        }
        // 一启动常会弹「使用以下方式打开」：没说用哪个就回来问，说了就替用户点那一个。
        // 没有分身的手机不会弹这个选择器，所以最多只等 900ms，不白等 2.5 秒。
        Wx s = cur;
        if (s != null) {
            long end = SystemClock.uptimeMillis() + (clone ? 2500 : 900);
            while (SystemClock.uptimeMillis() < end && !s.chooserShown()) sleepMs(120);
            if (s.chooserShown()) {
                int cnt = s.chooserCount();
                if (cnt <= 1) cnt = 2;
                setCloneCount(c, cnt);
                if (unspecified) {
                    W("WXTEST", "打开微信弹出选择器（" + cnt + " 个），未指定 → 返回询问");
                    s.performGlobalAction(GLOBAL_ACTION_HOME);
                    return askText(cnt);
                }
                int idx = Math.max(0, chooserIndex(which));
                // 这个系统选择器很挑手势：点一下不一定生效，还会停在原地。
                // 以前点完就报成功，于是「说微信1 却一直进不去」。现在必须看到它消失才算数。
                boolean ok = false;
                for (int t = 0; t < 3 && !ok; t++) {
                    boolean hit;
                    if (t == 0) hit = s.tapChooser(idx);
                    else if (t == 1) hit = s.clickChooserNode(idx);
                    else hit = s.tapChooserOcr(idx);
                    if (!hit) { sleepMs(220); continue; }
                    long e2 = SystemClock.uptimeMillis() + 1200;
                    while (SystemClock.uptimeMillis() < e2) {
                        if (!s.chooserShown()) { ok = true; break; }
                        sleepMs(100);
                    }
                    if (!ok) W("WXTEST", "选择器还停在那儿，换一种点法再试（第 " + (t + 2) + " 次）");
                }
                sleepMs(700);
                return ok ? "已经在这台手机上打开「微信" + (idx + 1) + "」。"
                        : "手机上装了微信分身，系统弹了「使用以下方式打开」，但没能点进去。"
                        + "请让用户手动打开一次微信，再说一次。";
            }
        }
        return "已经在这台手机上打开「" + v.label + "」。";
    }

    private static boolean launch(Context c, Variant v) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(new ComponentName(v.pkg, v.activity));
        i.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return Launch.go(c, i);
    }

    // ============================ 发消息（阻塞等结果） ============================

    /** 状态机的每一步。 */
    private static final int S_WAIT = 0;    // 等微信窗口
    private static final int S_SEARCH = 1;  // 点右上角搜索
    private static final int S_TYPE = 2;    // 输入联系人
    private static final int S_PICK = 3;    // 点搜索结果
    private static final int S_ENTER = 4;   // 从详细资料点「发消息」/ 等会话页
    private static final int S_INPUT = 5;   // 在会话里输入内容
    private static final int S_SEND = 6;    // 点发送
    private static final int S_CONFIRM = 7; // 确认已发出

    private static final class Job {
        final String pkg, activity, contact, msg;
        final long deadline;
        volatile boolean done;
        volatile int code;
        volatile String text = "";

        int step = S_WAIT;
        int tries, backs, nullRoot, chooserTries;
        long stepStart, lastAct, typedAt, sentAt, lastOcr;
        boolean typed, msgTyped, retapped;
        boolean ocrRunning;
        Rect ocrRect;
        final List<String> diag = new ArrayList<>();

        int whichIdx;

        Job(String pkg, String activity, String contact, String msg, long deadline, int whichIdx) {
            this.pkg = pkg;
            this.activity = activity;
            this.contact = contact;
            this.msg = msg;
            this.deadline = deadline;
            this.whichIdx = whichIdx;
            this.stepStart = SystemClock.uptimeMillis();
        }

        void note(String s) {
            if (diag.size() > 14) return;
            diag.add(s);
        }
    }

    public static Result send(Context c, String contact, String msg, String which, long timeoutMs) {
        return send(c, contact, msg, which, "", timeoutMs);
    }

    /**
     * 名字校准：语音输入常把名字听成同音不同字（「张伟」听成「张威」）。
     * 用户确认正确写法后，把「错写法→正确写法」记下来，以后同一个错名字直接用对的去搜。
     * correct 非空时当场记下；为空时查表。
     */
    private static String calibrate(Context c, String said, String correct) {
        String s = said == null ? "" : said.trim();
        String r = correct == null ? "" : correct.trim();
        if (s.isEmpty()) return s;
        try {
            android.content.SharedPreferences sp = c.getApplicationContext()
                    .getSharedPreferences(SP, Context.MODE_PRIVATE);
            if (!r.isEmpty() && !r.equals(s)) {
                sp.edit().putString("alias_" + s, r).commit();
                W("WXTEST", "名字校准：记住「" + s + "」→「" + r + "」");
                return r;
            }
            String hit = sp.getString("alias_" + s, "");
            if (!hit.isEmpty() && !hit.equals(s)) {
                W("WXTEST", "名字校准：按记住的「" + s + "」→「" + hit + "」");
                return hit;
            }
        } catch (Throwable ignored) {}
        return s;
    }

    public static Result send(Context c, String contact, String msg, String which,
                              String correct, long timeoutMs) {
        if (I == null) {
            return new Result(BLOCKED, "微信自动操作的「无障碍服务」没连上。"
                    + "请让用户打开「小智MCP控制台」→ 设置 → 权限设置，看到「无障碍服务」显示已允许的话，"
                    + "就到手机系统设置 → 无障碍 里把「小智控制台·微信自动操作」关掉再打开一次（有时系统会留一个断开的旧实例）。"
                    + "然后再让我发一次。");
        }
        if (TextUtils.isEmpty(contact) || TextUtils.isEmpty(msg)) {
            return new Result(BLOCKED, "缺少联系人或消息内容，未发送。");
        }
        // 名字校准：语音听错常常同音不同字。用过一次就会记住，下次直接按对的写法去搜。
        final String said = contact.trim();
        final String real = calibrate(c, said, correct);
        if (!real.equals(said)) W("WXTEST", "名字校准后：用「" + real + "」去搜（用户说的是「" + said + "」）");
        contact = real;
        final String note = real.equals(said) ? ""
                : "（名字按校准用「" + real + "」发的，" + "原话是「" + said + "」）";
        List<Variant> vs = variants(c);
        if (vs.isEmpty()) return new Result(BLOCKED, "这台手机没装微信。");
        // 「没说用哪个」：空、或者含糊地说「微信」——有分身时必须先问，不能替用户选
        boolean unspecified = TextUtils.isEmpty(which) || plainWx(which);
        Variant v = unspecified ? null : pick(c, which);
        if (v == null) {
            if (vs.size() > 1) return new Result(AMBIGUOUS, ambiguousText(vs));
            if (!unspecified) return new Result(BLOCKED, notFoundText(vs, which));
            v = vs.get(0);
        }
        // 以前现场探到过这台机器有分身：这次又没说用哪个，直接返回询问，不必再把微信拉起来探一遍
        if (unspecified) {
            int known = cloneCount(c);
            if (known > 1) {
                W("WXTEST", "记得这台手机有 " + known + " 个微信 → 立刻返回询问，不启动微信");
                return new Result(AMBIGUOUS, askText(known));
            }
        }
        String screen = screenProblem(c);
        if (screen != null) return new Result(BLOCKED, screen);

        // 同一条内容 30 秒内只真发一次：小智重试、我这边超时回话，都不会导致刷屏
        final String sig = contact + "\u0001" + msg;
        if (recentlySent(c, sig)) {
            return new Result(OK, "这条刚刚已经给「" + contact + "」发过了，这次没有再发一遍。");
        }
        if (!BUSY.compareAndSet(false, true)) {
            return new Result(BLOCKED, "上一条还在发送中，这次没有再发一遍。等我把上一条的结果说完就行。");
        }
        try {
        synchronized (LOCK) {
            // 「微信2」→ 落到系统选择器里的第 2 项；没说用哪个就传 -1，
            // 由 preOpen 决定：有分身就返回询问，没有分身（不弹选择器）才直接用本体。
            int wi = unspecified ? -1 : Math.max(0, chooserIndex(which));
            // 先把微信拉到前台并退回首页（分身机必须先点掉系统选择器）
            I.clearLog();   // 放在 preOpen 之前，打开微信的耗时也留在日志里
            String pre = I.preOpen(v, wi);
            if (pre != null) {
                if (pre.startsWith(ASK)) return new Result(AMBIGUOUS, pre.substring(ASK.length()));
                return new Result(BLOCKED, pre);
            }
            // 真机上微信常把无障碍节点整棵藏起来，这种情况改走「截图识别 + 剪贴板」
            if (!I.nodesReadable()) {
                Result r = I.runOcr(contact, msg, timeoutMs);
                W("WXTEST", "runOcr 返回 code=" + r.code + " → " + r.text);
                if (r.code == OK && !note.isEmpty()) return new Result(OK, r.text + note);
                return r;
            }
            Job j = new Job(v.pkg, v.activity, contact, msg, SystemClock.uptimeMillis() + timeoutMs, wi);
            I.begin(j);
            try {
                synchronized (j) {
                    while (!j.done) {
                        long left = j.deadline - SystemClock.uptimeMillis();
                        if (left <= 0) break;
                        j.wait(Math.min(left, 400));
                    }
                }
            } catch (InterruptedException ignored) {}
            if (!j.done) {
                I.abort(j);
                Job fin = j;
                // 已经点到「发送」那一步了，消息可能真发出去了，也记下来，别让重试再发一遍
                if (fin.step >= S_SEND) markSent(c, contact, msg);
                return new Result(TIMEOUT, "微信操作没能在 " + (timeoutMs / 1000)
                        + " 秒内完成，停在第 " + (fin.step + 1) + " 步（" + stepName(fin.step) + "）。"
                        + tail(fin));
            }
            if (j.code == OK_UNSURE && j.step >= S_SEND) markSent(c, contact, msg);
            if (j.code == OK && !note.isEmpty()) return new Result(OK, j.text + note);
            return new Result(j.code, j.text);
        }
        } finally {
            // 兜底：任何路径返回前都确保输入法已切回用户原来的，绝不留我们的键盘。
            // ImeCtl.restore 幂等——没有记录时是空操作。
            try { if (I != null) ImeCtl.restore(I); } catch (Throwable ignored) {}
            BUSY.set(false);
        }
    }

    /** 这个「联系人 + 内容」是不是刚刚才发过（30 秒内）。 */
    private static boolean recentlySent(Context c, String sig) {
        try {
            android.content.SharedPreferences p =
                    c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
            String last = p.getString(K_SIG, "");
            long at = p.getLong(K_AT, 0L);
            if (last == null || !last.equals(sig)) return false;
            long now = System.currentTimeMillis();
            return now >= at && now - at < DEDUP_MS;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 记下「已经点过发送」：以点发送的时间为准，重试不会重复刷消息。 */
    private static void markSent(Context c, String contact, String msg) {
        try {
            if (contact == null || msg == null) return;
            android.content.SharedPreferences p =
                    c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
            p.edit()
                    .putString(K_SIG, contact + "\u0001" + msg)
                    .putLong(K_AT, System.currentTimeMillis())
                    .commit();
        } catch (Throwable ignored) {}
    }

    // ==================== 真机路线：截图 OCR + 剪贴板粘贴 ====================
    // 依据：微信在不少国产 ROM 上把无障碍节点整棵藏起来（根节点 bounds 全 0），
    // 只认节点树的流程在真机上一步也走不动。这条路线只靠「截屏识别 + 长按粘贴」，
    // 不换用户的输入法，每一步都要求屏幕上出现证据，3 秒内没证据就失败返回。

    /** 节点树能不能读到微信内容。真机上多半读不到，那就得走 OCR。 */
    private boolean nodesReadable() {
        try {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            return r != null && isWxPkg(pkgOf(r)) && countNodes(r) > 3;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 当前最前面那个窗口的包名。窗口列表读不到再退回活动根节点。 */
    private String topPkg() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            String any = null;
            if (ws != null) {
                for (AccessibilityWindowInfo w : ws) {
                    if (w == null) continue;
                    if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) continue;
                    CharSequence p = r.getPackageName();
                    if (p == null) continue;
                    String s = p.toString();
                    if (any == null) any = s;
                    if (w.isFocused() || w.isActive()) return s;
                }
            }
            if (any != null) return any;
        } catch (Throwable ignored) {}
        return pkgOf(getRootInActiveWindow());
    }

    /** 微信是不是在前台：看窗口包名，节点读不到也不影响判断。 */
    private boolean wxFront() {
        try {
            return isWxPkg(topPkg());
        } catch (Throwable e) {
            return false;
        }
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    /**
     * 流程日志：写 Logcat 的同时落一份到应用私有目录。
     * 华为真机会把三方应用的 Log.i 过滤掉（logcat 里一条都没有），
     * 所以排查问题必须靠这份文件：adb shell run-as 包名 cat files/wxflow.log
     */
    static void W(String tag, String msg) {
        Log.e(tag, msg);
        try {
            Wx s = I;
            if (s == null) return;
            java.io.File f = new java.io.File(s.getFilesDir(), "wxflow.log");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            String line = new java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA)
                    .format(new java.util.Date()) + " " + msg + "\n";
            out.write(line.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {}
    }

    /** 每次开始新一轮发送前清空日志，避免几十次的记录混在一起。 */
    private void clearLog() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "wxflow.log");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {}
    }

    /** 系统「使用以下方式打开」选择器（装了微信分身的手机每次启动都会弹）。 */
    private boolean chooserShown() {
        // 先看窗口包名：华为选择器是 com.huawei.android.internal.app，比读文字稳
        String p = topPkg();
        if (p != null) {
            String q = p.toLowerCase(Locale.ROOT);
            if (q.contains("internal.app") || q.contains("intentresolver")
                    || q.contains("chooser")) return true;
        }
        // 再退回文字判断
        try {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r == null) return false;
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            collect(r, all, 0);
            for (AccessibilityNodeInfo n : all) if (text(n).contains("使用以下方式打开")) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * 选择器里那几个「微信」条目，按「本体在前、分身在后」排好。
     *
     * 跨机型要点（真机验证）：
     * - 华为/EMUI 上两个条目的文字都叫「微信」，真正区分本体/分身的是 content-desc
     *   （本体 desc="微信"、分身 desc="微信分身"）；所以既要认 text 也要认 desc。
     * - 其它 ROM / 语言可能是 WeChat、微信分身、双开、Clone 等措辞，一律宽松匹配。
     * - 排序先按「是不是分身」（本体优先），同档再按屏幕从左到右——
     *   这样用户说的「微信1/本体」和「微信2/分身」在任何机型上都对得上。
     */
    private List<AccessibilityNodeInfo> chooserItems() {
        List<AccessibilityNodeInfo> items = new ArrayList<>();
        try {
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            collect(getRootInActiveWindow(), all, 0);
            for (AccessibilityNodeInfo n : all) {
                String t = text(n).trim(), d = desc(n).trim();
                String both = (t + " " + d).toLowerCase(Locale.ROOT);
                // 必须像微信（本体或分身）
                boolean wx = both.contains("微信") || both.contains("wechat") || both.contains("weixin");
                if (!wx) continue;
                // 排除标题栏与「仅此一次/总是」这类按钮
                if (both.contains("使用以下方式") || both.contains("complete action")
                        || both.contains("打开方式") || both.contains("仅此一次")
                        || both.contains("总是") || both.contains("just once")
                        || both.contains("always")) continue;
                if (bounds(n).width() <= 0) continue;
                items.add(n);
            }
        } catch (Throwable ignored) {}
        // 排序：本体在前、分身在后；同档按屏幕从左到右
        final java.util.Comparator<AccessibilityNodeInfo> cmp = (p, q) -> {
            boolean pc = isCloneItem(p), qc = isCloneItem(q);
            if (pc != qc) return pc ? 1 : -1;
            return Integer.compare(bounds(p).left, bounds(q).left);
        };
        try { java.util.Collections.sort(items, cmp); } catch (Throwable ignored) {}
        return items;
    }

    /** 某个选择器条目是不是「分身/克隆」：看 content-desc 与文字里的分身关键词。 */
    private boolean isCloneItem(AccessibilityNodeInfo n) {
        String s = (text(n) + " " + desc(n)).toLowerCase(Locale.ROOT);
        return s.contains("分身") || s.contains("clone") || s.contains("双开")
                || s.contains("第二") || s.contains("2") && s.contains("微信");
    }

    /** 选择器里到底有几个微信：先数节点，节点读不到就数截图上的文字。 */
    private int chooserCount() {
        int n = chooserItems().size();
        if (n > 0) return n;
        try {
            List<Ocr.L> ls = Ocr.scan();
            int H = Ocr.lastH;
            if (H <= 0) return 0;
            int c = 0;
            for (Ocr.L l : ls) {
                String t = l.text.replace(" ", "");
                if (t.equals("微信") || t.equals("微信分身")) {
                    if (l.box.centerY() > H * 0.45f) c++;
                }
            }
            return c;
        } catch (Throwable e) {
            return 0;
        }
    }

    /** 在选择器里点第 idx 个「微信」（从屏幕左到右数）。 */
    private boolean tapChooser(int idx) {
        try {
            List<AccessibilityNodeInfo> items = chooserItems();
            if (items.isEmpty()) {
                W("WXTEST", "选择器：读不到「微信」条目");
                return false;
            }
            int pick = Math.max(0, Math.min(idx, items.size() - 1));
            Rect r = bounds(items.get(pick));
            boolean ok = tapXY(r.centerX(), r.centerY());
            W("WXTEST", "选择器点第 " + (pick + 1) + " 个微信 @" + r.centerX() + "," + r.centerY()
                    + " 手势=" + ok + " 共" + items.size() + "个");
            if (!ok) {
                // 手势被拒时退回无障碍点击
                AccessibilityNodeInfo n = items.get(pick);
                AccessibilityNodeInfo up = n;
                for (int i = 0; i < 3 && up != null && !up.isClickable(); i++) up = up.getParent();
                ok = (up != null && up.performAction(AccessibilityNodeInfo.ACTION_CLICK));
                W("WXTEST", "选择器改用点击节点=" + ok);
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 节点读不出来时，用截图 OCR 在选择器里点第 idx 个「微信」。 */
    private boolean clickChooserNode(int idx) {
        try {
            List<AccessibilityNodeInfo> items = chooserItems();
            if (items.isEmpty()) return false;
            int pick = Math.max(0, Math.min(idx, items.size() - 1));
            AccessibilityNodeInfo up = items.get(pick);
            for (int i = 0; i < 4 && up != null && !up.isClickable(); i++) up = up.getParent();
            boolean ok = up != null && up.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            W("WXTEST", "选择器改用无障碍点击条目=" + ok);
            return ok;
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean tapChooserOcr(int idx) {
        List<Ocr.L> ls = Ocr.scan();
        int H = Ocr.lastH;
        if (H <= 0) return false;
        List<Ocr.L> items = new ArrayList<>();
        for (Ocr.L l : ls) {
            String t = l.text.replace(" ", "").toLowerCase(Locale.ROOT);
            boolean wx = t.contains("微信") || t.contains("wechat") || t.contains("weixin");
            if (!wx) continue;
            if (t.contains("使用以下方式") || t.contains("打开方式")) continue;
            if (l.box.centerY() < H * 0.45f) continue;
            items.add(l);
        }
        if (items.isEmpty()) return false;
        // 本体在前、分身在后；同档按左到右
        final java.util.Comparator<Ocr.L> cmp = (p, q) -> {
            boolean pc = p.text.contains("分身") || p.text.toLowerCase(Locale.ROOT).contains("clone");
            boolean qc = q.text.contains("分身") || q.text.toLowerCase(Locale.ROOT).contains("clone");
            if (pc != qc) return pc ? 1 : -1;
            return Float.compare(p.box.centerX(), q.box.centerX());
        };
        java.util.Collections.sort(items, cmp);
        Ocr.L it = items.get(Math.max(0, Math.min(idx, items.size() - 1)));
        return tapXY(it.box.centerX(), it.box.centerY());
    }

    /**
     * 先把微信的后台进程杀掉，再重新打开。
     *
     * 为什么必须这一步：微信被正常切到后台时，会把它当时停留的聊天页一起留着，
     * 再启动就直接回到那个群聊，右上角的搜索图标根本不在。把进程杀掉后，任务栈是空的，
     * 重新启动一定落在首页（微信/通讯录/发现/我 四个标签那页）。
     *
     * 微信在前台时不能直接 kill（系统只允许杀后台进程），所以先按一次 Home 让它退到后台。
     */
    private void killWx(String pkg) {
        try {
            if (wxFront()) {
                performGlobalAction(GLOBAL_ACTION_HOME);
                sleepMs(800);
            }
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            am.killBackgroundProcesses(pkg);
            sleepMs(500);
            // 华为这类定制系统第一次常常只是"标记"，补一刀更稳
            am.killBackgroundProcesses(pkg);
            sleepMs(700);
            W("WXTEST", "已请求杀掉微信后台进程：" + pkg);
        } catch (Throwable e) {
            W("WXTEST", "杀微信后台失败：" + e);
        }
    }

    /** 把微信拉到前台（处理分身选择器），再退回到微信首页。返回 null 表示成功。 */
    private String preOpen(Variant v, int wi) {
        long t0 = SystemClock.uptimeMillis();
        // 提速要点：以前每次发送都先杀微信进程再冷启动，华为上这一步要 5~10 秒，
        // 这就是「说完用哪个微信，还要十几秒才打开」的主要原因。
        // 现在分三种情况：
        //   1. 有分身（必须走系统选择器）→ 退到桌面再拉起，选择器才会稳定出现；
        //   2. 没分身但微信在后台 → 直接热启动（0.5~1.5 秒）；
        //   3. 没分身且已经在前台 → 什么都不做，直接用它现在的页面。
        boolean clone = hasClone(this);
        boolean front = wxFront();
        if (clone && wi >= 0) {
            if (front) {
                performGlobalAction(GLOBAL_ACTION_HOME);
                sleepMs(220);
            }
            launch(this, v);
            W("WXTEST", "有分身：从桌面重新拉起微信 + " + (SystemClock.uptimeMillis() - t0) + "ms");
        } else if (!front) {
            launch(this, v);
            W("WXTEST", "微信在后台，热启动 + " + (SystemClock.uptimeMillis() - t0) + "ms");
        } else {
            W("WXTEST", "微信已在前台，不再重复启动");
        }
        // 冷启动（进程被系统清掉时）在华为上会被拖到 5~10 秒：给足时间，3 秒还没动静补一次启动
        long end = SystemClock.uptimeMillis() + 12000;
        long relaunchedAt = SystemClock.uptimeMillis();
        int relaunch = 0;
        int ct = 0;
        while (SystemClock.uptimeMillis() < end) {
            if (wxFront()) break;
            if (!chooserShown() && relaunch < 2
                    && SystemClock.uptimeMillis() - relaunchedAt > 3000) {
                relaunch++;
                relaunchedAt = SystemClock.uptimeMillis();
                W("WXTEST", "微信还没起来，补一次启动请求（第 " + relaunch + " 次）");
                launch(this, v);
            }
            if (chooserShown()) {
                if (ct >= 3) return "手机上装了微信分身，系统一直弹「使用以下方式打开」，自动点微信没进去。"
                        + "请让用户先手动打开一次微信，再说一次。";
                ct++;
                int cnt = chooserCount();
                if (cnt <= 1) cnt = 2;
                // 能弹出选择器，就说明这台机器上确实不止一个微信，记下来，下次不用再探一遍
                setCloneCount(this, cnt);
                if (wi < 0) {
                    // 没说用哪个微信：绝不替用户点第一个，退回桌面，把选择交给小智去问
                    W("WXTEST", "检测到 " + cnt + " 个微信，调用方没指定用哪个 → 返回询问（已用 "
                            + (SystemClock.uptimeMillis() - t0) + "ms）");
                    performGlobalAction(GLOBAL_ACTION_HOME);
                    sleepMs(400);
                    return ASK + askText(cnt);
                }
                W("WXTEST", "按 which 选第 " + (wi + 1) + " 个微信（共 " + cnt + " 个）");
                // 这个系统选择器很挑手势：点一下不一定生效，还会停在原地。
                // 以前点完就往下走，于是「说了微信1 却一直进不去」。必须看到它消失才算点中。
                int idx = Math.max(0, wi);
                boolean gone = false;
                for (int t = 0; t < 3 && !gone; t++) {
                    boolean hit = t == 0 ? tapChooser(idx)
                            : (t == 1 ? clickChooserNode(idx) : tapChooserOcr(idx));
                    if (!hit) { sleepMs(220); continue; }
                    long e2 = SystemClock.uptimeMillis() + 1200;
                    while (SystemClock.uptimeMillis() < e2) {
                        if (!chooserShown()) { gone = true; break; }
                        sleepMs(100);
                    }
                    if (!gone) W("WXTEST", "选择器还停在那儿，换一种点法（第 " + (t + 2) + " 次）");
                }
                if (gone) {
                    W("WXTEST", "选择器已关掉，进微信");
                    sleepMs(500);
                } else {
                    sleepMs(300);
                }
                continue;
            }
            sleepMs(350);
        }
        if (!wxFront()) {
            return "微信没能打开到前台（屏幕上是别的东西）。"
                    + "请让用户到「小智MCP控制台」→ 设置 → 后台保活，把「后台弹出界面」打开后重试。";
        }
        // 微信会恢复上次停留的位置（常常是某个群聊或搜索页），必须先回到首页。
        // 关键区别：微信的「微信/通讯录/发现/我」四个 tab 都算一级页面，
        // 在这一层按返回会直接退到桌面、甚至把微信关掉（用户反馈过「别返没了」）。
        // 所以：一级页面一律点「微信」tab，只有更深的页面（聊天页、详细资料、搜索页）才按返回。
        // 另外键盘开着时返回键只收键盘，不算退页面，先把键盘收掉。
        long th = SystemClock.uptimeMillis();
        for (int i = 0; i < 6; i++) {
            if (isWxMain()) {
                W("WXTEST", "已回到微信首页 + " + (SystemClock.uptimeMillis() - th) + "ms");
                return null;
            }
            if (!wxFront()) {
                // 退过头了（微信跑到后台/桌面）：别再按返回，直接拉回来
                W("WXTEST", "微信退到后台了 → 重新拉起来");
                launch(this, v);
                sleepMs(1100);
                continue;
            }
            if (imeShown()) {
                closeKeyboard();
                continue;
            }
            if (onWxLauncher()) {
                W("WXTEST", "停在微信一级页面（发现/我 等 tab）→ 点「微信」tab，不按返回");
                tapWxTab();
                sleepMs(420);
                continue;
            }
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleepMs(420);
        }
        if (isWxMain()) return null;
        // 确实退不回去（进程状态乱了）：这时才杀一次后台重开
        W("WXTEST", "退不回首页，杀后台重开一次");
        killWx(v.pkg);
        launch(this, v);
        sleepMs(2500);
        for (int i = 0; i < 3; i++) {
            if (isWxMain()) return null;
            if (!wxFront()) break;
            if (onWxLauncher()) { tapWxTab(); sleepMs(420); continue; }
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleepMs(500);
        }
        return isWxMain() ? null : "微信没能回到首页（按了几次返回都还在别的页面）。";
    }

    /**
     * 微信一级页面判定（四个 tab 那一层）。
     * 有页面切换事件时最准：微信首页的 Activity 是 ...ui.LauncherUI；
     * 没事件时退回看底部导航，同时出现「通讯录」和「发现」就说明底部 tab 栏在。
     */
    private boolean onWxLauncher() {
        // 与 isWxMain 同理：不能只信 curCls（华为双开下会报 LauncherUI 但屏幕仍在聊天页）。
        // 用强制 OCR 看底部 tab 栏判定一级页面。
        List<Ocr.L> ls = Ocr.scan(true);
        int h = Ocr.lastH;
        if (h <= 0) return false;
        boolean tab1 = false, tab2 = false;
        for (Ocr.L l : ls) {
            if (l.box.centerY() < h * 0.86f) continue;
            String t = l.text.replace(" ", "");
            if (t.contains("通讯录")) tab1 = true;
            if (t.contains("发现")) tab2 = true;
        }
        return tab1 || tab2;
    }

    /** 现在是不是停在「微信」这个 tab（顶部左上角就是「微信」两个字）。 */
    private boolean onWxChatTab() {
        List<Ocr.L> ls = Ocr.scan();
        int h = Ocr.lastH;
        if (h <= 0) return false;
        for (Ocr.L l : ls) {
            if (l.box.centerY() > h * 0.12f) continue;
            String t = l.text.replace(" ", "");
            if (t.equals("微信") || t.startsWith("微信")) return true;
        }
        return false;
    }

    /**
     * 点底部导航最左边那个 tab（就是「微信」）。
     * 用 OCR 找底部那一排文字里最靠左的，找不到才按比例点左下角。
     */
    private void tapWxTab() {
        int W = realW(), H = realH();
        List<Ocr.L> ls = Ocr.scan();
        int h = Ocr.lastH > 0 ? Ocr.lastH : H;
        Ocr.L left = null;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) h;
            if (cy < 0.86f || cy > 0.995f) continue;
            String t = l.text.replace(" ", "");
            if (!(t.equals("微信") || t.contains("通讯录") || t.equals("发现") || t.equals("我"))) continue;
            if (left == null || l.box.centerX() < left.box.centerX()) left = l;
        }
        if (left != null) {
            W("WXTEST", "点「微信」tab @" + left.box.centerX() + "," + left.box.centerY());
            tapXY(left.box.centerX(), left.box.centerY());
            return;
        }
        int ty = Math.min((int) (H * 0.955f), H - 60);
        W("WXTEST", "没认出底部 tab，按比例点左下角 @" + (int) (W * 0.1f) + "," + ty);
        tapXY((int) (W * 0.1f), ty);
    }

    /** 这台机器上是不是真有微信分身（现场扫到过，或者以前弹过选择器）。 */
    private static boolean hasClone(Context c) {
        if (cloneCount(c) > 1) return true;
        try {
            return variants(c).size() > 1;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 微信首页的标志：微信得真的在前台，而且底部导航里「通讯录」和「发现」都在。
     * 为什么要两个都认：桌面上也有一个叫「微信」的图标，只认一个词会在桌面上误判成「已经回首页」，
     * 然后就在桌面上点放大镜、长按，整条流程白跑一遍（真机上踩到过）。
     */
    private boolean isWxMain() {
        // 微信必须真的在前台：这条先挡住桌面上的「微信」图标，后面就不怕误判了。
        if (!wxFront()) return false;
        // 不能只信 curCls！真机出现过：dumpsys 报 LauncherUI（首页），
        // 但屏幕实际还停在聊天页（华为双开/任务栈诡异状态）。只信 curCls 会误判成
        // 「已回首页」→ 后面在聊天页上点放大镜、粘搜索框，全部落空。
        // 因此一律用【强制 OCR】看真实屏幕：顶部有「微信」标题 或 底部有 tab 栏才算首页。
        List<Ocr.L> ls = Ocr.scan(true);   // force：必须重新截图，绝不用缓存旧屏
        int h = Ocr.lastH;
        if (h <= 0 || ls == null || ls.isEmpty()) return false;
        boolean topWechat = false, bottomTab = false;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) h;
            String t = l.text.replace(" ", "");
            if (cy <= 0.12f && (t.equals("微信") || t.startsWith("微信"))) topWechat = true;
            if (cy >= 0.86f && (t.contains("通讯录") || t.contains("发现"))) bottomTab = true;
        }
        W("WXTEST", "isWxMain 强制OCR: curCls=" + curCls + " 顶部微信=" + topWechat + " 底部tab=" + bottomTab);
        return topWechat || bottomTab;
    }

    /**
     * 现在是不是就停在这个联系人的聊天页里。
     * 两个条件都得满足：Activity 是聊天页（节点事件给的，最可靠），
     * 并且页面顶部那一行标题就是这个备注。搜索结果页顶部也有名字，所以不能只看标题。
     */
    private boolean chatWith(String contact) {
        if (!isChatActivity()) return false;
        String key = contact.replace(" ", "").trim();
        if (key.isEmpty()) return false;
        List<Ocr.L> ls = Ocr.scan();
        int h = Ocr.lastH;
        if (h <= 0) return false;
        for (Ocr.L l : ls) {
            if (l.box.centerY() > h * 0.13f) continue;
            String t = l.text.replace(" ", "").trim();
            if (t.isEmpty()) continue;
            if (t.contains(key)) return true;
            if (key.contains(t) && t.length() >= 2) return true;
        }
        return false;
    }

    /** 屏幕上有没有这几个词里的任意一个（限定纵向区间，比例 0~1）。 */
    private boolean ocrHasAny(String[] keys, float minY, float maxY) {
        List<Ocr.L> ls = Ocr.scan();
        if (Ocr.lastH <= 0) return false;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) Ocr.lastH;
            if (cy < minY || cy > maxY) continue;
            String t = l.text.replace(" ", "");
            for (String k : keys) if (t.contains(k)) return true;
        }
        return false;
    }

    private boolean ocrHas(String key, float minY, float maxY) {
        return ocrHasAny(new String[]{key}, minY, maxY);
    }

    /**
     * 底部是不是语音输入（OCR 认到「按住」或「说话」）。
     * @param force true=强制重新截图。刚进聊天页时上一屏（搜索结果）的 OCR 缓存还在，
     *              必须 force 才能真正看到当前页的「按住 说话」，否则误判成文字模式、漏切。
     */
    private boolean voiceOnScreen(boolean force) {
        List<Ocr.L> ls = Ocr.scan(force);
        if (Ocr.lastH <= 0) return false;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) Ocr.lastH;
            if (cy < 0.86f || cy > 1f) continue;
            String t = l.text.replace(" ", "");
            if (t.contains("按住") || t.contains("说话")) return true;
        }
        return false;
    }

    /** 找一行包含 key 的文字，返回它的框（限定纵向区间）。 */
    private Ocr.L ocrLine(String key, float minY, float maxY) {
        List<Ocr.L> ls = Ocr.scan();
        if (Ocr.lastH <= 0) return null;
        Ocr.L best = null;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) Ocr.lastH;
            if (cy < minY || cy > maxY) continue;
            if (!l.text.replace(" ", "").contains(key)) continue;
            if (best == null || l.box.centerY() < best.box.centerY()) best = l;
        }
        return best;
    }

    /**
     * 等到屏幕上出现这几个词之一；超时返回 false。
     * 说明：微信在真机上不认无障碍 ACTION_SET_TEXT，所以这里不走「直接写入」，
     * 一律用系统长按菜单里的「粘贴」。
     */
    private boolean ocrWait(String[] keys, long ms, float minY, float maxY) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (ocrHasAny(keys, minY, maxY)) return true;
            sleepMs(120);
        }
        return false;
    }

    /** 找到某个词并点它（限定纵向区间）。 */
    private boolean ocrTapIn(String key, long ms, float minY, float maxY) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            List<Ocr.L> ls = Ocr.scan();
            if (Ocr.lastH > 0) {
                for (Ocr.L l : ls) {
                    float cy = l.box.centerY() / (float) Ocr.lastH;
                    if (cy < minY || cy > maxY) continue;
                    if (l.text.replace(" ", "").contains(key)) {
                        tapXY(l.box.centerX(), l.box.centerY());
                        return true;
                    }
                }
            }
            sleepMs(300);
        }
        return false;
    }

    /** 长按（毫秒）。 */
    private boolean longPress(int x, int y, long ms) {
        try {
            Ocr.invalidate();
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(300, ms)))
                    .build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    private static void setClip(Context c, String s) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && !TextUtils.isEmpty(s)) {
                cm.setPrimaryClip(ClipData.newPlainText("xiaozhi", s));
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 输入法是不是开着。看窗口类型，不靠屏幕上的按键文字 —— 点明这类特殊键盘
     * 底部可能根本认不出「按键文字」，靠 OCR 数会误判成"没开键盘"。
     * 拿不到窗口列表时退回 OCR 兜底。
     */
    private boolean imeShown() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws != null && !ws.isEmpty()) {
                for (AccessibilityWindowInfo w : ws) {
                    if (w == null) continue;
                    // 只看窗口类型就够：点明键盘的 root 节点经常取不到（getRoot 返回 null），
                    // 一旦再要求 root 非空，就会把"键盘明明开着"误判成"没开"，
                    // 于是不发返回键，键盘一直挡在下面，长按全落在候选条上（真机踩过）。
                    if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
                }
                return false;
            }
        } catch (Throwable ignored) {}
        // 窗口列表拿不到：数底部按键文字兜底
        List<Ocr.L> ls = Ocr.scan();
        if (Ocr.lastH <= 0) return false;
        int keys = 0;
        for (Ocr.L l : ls) if (l.box.centerY() > Ocr.lastH * 0.55f) keys++;
        return keys >= 5;
    }

    /**
     * 聊天页输入栏的纵向位置。
     * 真机实测（1020×2250 截图）：输入框灰底在 y 2002~2114，中心 2058，也就是 0.914H；
     * 下面 2140 起才是系统导航条。落点必须落在 2002~2114 这条带子里，
     * 按 0.845H 会点在上方的消息气泡上（长按会弹出「复制/引用/转发」）。
     * 有「发送」或「按住 说话」那行文字就拿它当锚点，没有才用实测比例。
     */
    private int inputBarY(List<Ocr.L> ls, int H) {
        int best = Integer.MIN_VALUE;
        if (H > 0) {
            for (Ocr.L l : ls) {
                float cy = l.box.centerY() / (float) H;
                if (cy < 0.72f || cy > 0.96f) continue;
                String t = l.text.replace(" ", "");
                if (t.contains("发送") || t.contains("按住") || t.contains("说话")
                        || t.contains("松开发送")) best = Math.max(best, l.box.centerY());
            }
        }
        return best != Integer.MIN_VALUE ? best : (int) (H * 0.914f);
    }

    /** 等键盘弹出来（点一下输入框之后键盘是异步冒出来的，太早发返回键会白发）。 */
    private boolean waitImeShown(long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (imeShown()) return true;
            sleepMs(60);
        }
        return imeShown();
    }

    /**
     * 收键盘：只发系统返回键（GLOBAL_ACTION_BACK），不点「收起」、不点空白。
     * 点明这类特殊键盘上点「收起」是不生效的，只有系统返回能真关掉。
     * 发完必须确认输入法窗口消失才算成功；最多 3 次、每次 600ms。
     */
    private boolean closeKeyboard() {
        // 键盘是异步弹出来的：刚点完可能"还没起来"，这时直接放过会误判成「本来就没开」，
        // 于是长按落在正弹出来的输入法候选条上，点到的是「粘贴：xxx」候选而不是菜单。
        // 所以没看到键盘也再等一口，仍没有才算真没收。
        if (!imeShown()) {
            sleepMs(220);
            if (!imeShown()) return true;
        }
        for (int i = 0; i < 3; i++) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            Ocr.invalidate();
            if (waitImeGone(700)) {
                sleepMs(120);   // 让输入法窗口落下去，别让下一拍长按撞上残留的候选条
                return true;
            }
        }
        return !imeShown();
    }

    /** 等键盘真的收下去，收到就立刻继续，不白等固定时长。 */
    private boolean waitImeGone(long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (!imeShown()) return true;
            sleepMs(100);
        }
        return false;
    }

    /**
     * 当前这一屏是不是微信搜索页（用文字证据判断，不猜坐标）。
     * 关键词给得多一点、并且容忍 OCR 错字：真机上「搜索」常被认成「艘索」，
     * 只认「搜索」两个字会误判成"没进搜索页"，白白重按一次（实测多花 8 秒）。
     */
    private boolean onSearchPage() {
        List<Ocr.L> ls = Ocr.scan();
        int H = Ocr.lastH;
        if (H <= 0) return false;
        for (Ocr.L l : ls) {
            float cy = l.box.centerY() / (float) H;
            String t = l.text.replace(" ", "").replace("\u00a0", "");
            if (cy <= 0.42f) {
                for (String k : new String[]{"最近在搜", "最常使用", "取消", "聊天记录",
                        "本地或网络", "网络结果", "最近", "最常"}) {
                    if (t.contains(k)) return true;
                }
            }
            // 顶部那一行：只要出现「搜」或「索」就算（OCR 常错成「艘索」）
            if (cy <= 0.13f && (t.contains("搜") || t.contains("索"))) return true;
        }
        return false;
    }

    private boolean waitSearchPage(long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (onSearchPage()) return true;
            sleepMs(100);
        }
        return onSearchPage();
    }

    /** 搜索框落点：页面最上面那一行文字的中点（提示词或已输入内容都行）。 */
    private int[] searchBoxPoint(int W, int H) {
        // 提速要点：搜索框的纵向位置是死的（顶部那一行，约 8.9%H），
        // 不再为了量它专门截一次屏识别（一次 0.5~0.8 秒）。
        // 落点 x 固定 0.35W，落在输入框内、避开右边的「搜索」字样。
        if (H <= 0) { H = realH(); }
        if (W <= 0) { W = realW(); }
        return new int[]{(int) (W * 0.35f), (int) (H * 0.089f)};
    }

    /**
     * 结果列表里的联系人候选。
     *
     * 真机上这一页长这样（540 宽的截图换算）：
     *   最常使用
     *   [头像] 阳光男孩          ← 这一行才是联系人，下面一行小字写着「联系人」
     *          联系人
     *   群聊 / 更多群聊 / 关注视频号 / 聊天记录 …
     *
     * 注意两个坑：
     *   1. 搜索框为空时这一页是「最近在搜」，里面也有「阳光男孩」，点了直接跳「搜一搜」网页。
     *      所以调用前必须确认名字真的进了搜索框（见 pasteName）。
     *   2. 有些版本最上面还有绿色「搜索 阳光男孩」建议行，同样跳网页。一律排掉。
     */
    private List<Ocr.L> resultCandidates(String contact, int boxY) {
        List<Ocr.L> ls = Ocr.scan();
        int H = Ocr.lastH;
        String key = contact.replace(" ", "");
        List<Ocr.L> out = new ArrayList<>();
        List<Ocr.L> strong = new ArrayList<>();
        for (Ocr.L l : ls) {
            String t = l.text.replace(" ", "");
            if (!t.contains(key)) continue;
            int cy = l.box.centerY();
            if (cy < boxY + 40) continue;                  // 顶部搜索框自己
            if (H > 0 && cy > H * 0.80f) continue;         // 底部按钮/输入栏
            if (t.startsWith("搜索") || t.startsWith("搜一搜")) continue;
            if (t.contains("搜索" + key)) continue;
            out.add(l);
            // 下一行小字是「联系人」的，才算真正的联系人条目
            for (Ocr.L n : ls) {
                if (n == l) continue;
                String nt = n.text.replace(" ", "");
                if (!nt.equals("联系人")) continue;
                int ny = n.box.centerY();
                if (ny > cy && ny - cy < H * 0.06f) { strong.add(l); break; }
            }
        }
        // 有「联系人」小字的排前面，其余按 y 从上到下
        List<Ocr.L> sorted = new ArrayList<>(strong);
        for (Ocr.L l : out) if (!sorted.contains(l)) sorted.add(l);        for (int a = 0; a < sorted.size(); a++)
            for (int b = a + 1; b < sorted.size(); b++)
                if (sorted.get(b).box.centerY() < sorted.get(a).box.centerY()) {
                    Ocr.L tmp = sorted.get(a);
                    sorted.set(a, sorted.get(b));
                    sorted.set(b, tmp);
                }
        return sorted;
    }

    /** 等结果列表里出现联系人候选（最多等 ms 毫秒）。 */
    private List<Ocr.L> waitResult(String contact, int boxY, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            List<Ocr.L> ls = resultCandidates(contact, boxY);
            if (!ls.isEmpty()) return ls;
            sleepMs(150);
        }
        return new ArrayList<>();
    }

    /** 现在是不是「搜一搜」网页结果页（点错「搜索」会到这里）。 */
    private boolean inSouYiSou() {
        return ocrHasAny(new String[]{"AI搜索", "贴图", "问一问", "搜一搜", "账号"}, 0f, 0.3f);
    }

    /**
     * 点完联系人之后判断是不是掉进了「搜一搜」。
     * 网页那一下要等它渲染，不能只看一眼；但底部出现「按住/发送」就说明已经在聊天页了，立刻返回。
     */
    private boolean inSouYiSouAfterTap() {
        for (int i = 0; i < 4; i++) {
            if (ocrHasAny(new String[]{"按住", "发送"}, 0.78f, 1f)) return false;
            if (inSouYiSou()) return true;
            sleepMs(450);
        }
        return false;
    }

    /**
     * 点开一个搜索结果之后，一次截图同时判断两件事：
     * 1 = 进聊天页了（底部出现「发送」或「按住 说话」）；2 = 掉进「搜一搜」网页了；0 = 还没看清。
     */
    private int afterTapKind() {
        long end = SystemClock.uptimeMillis() + 1600;
        boolean first = true;
        while (SystemClock.uptimeMillis() < end) {
            // 先看微信自己的页面类名：进了聊天页就不用再等识别，直接往下走。
            // （语音模式的兜底放在粘贴失败那一步：真遇到「按住 说话」再切文字输入，
            //   正常会话都是文字模式，不必每次白扫一屏。）
            if (isChatActivity()) {
                // 进了聊天页也要判一次语音模式：以前一律当文字模式，导致后面
                // 要么漏切、要么靠固定坐标盲点两下才切成文字。这里顺手看一眼底部。
                // ocrHasAny 自带缓存，不会为此多截一张图。
                lastChatVoice = ocrHasAny(new String[]{"按住", "说话"}, 0.86f, 1f);
                return 1;
            }
            // 第一次就用缓存（进会话前刚看过这一屏），不用白截一张
            List<Ocr.L> ls = Ocr.scan(!first);
            first = false;
            int H = Ocr.lastH;
            if (H > 0) {
                boolean chat = false, voice = false, sou = false, searchPage = false;
                for (Ocr.L l : ls) {
                    float cy = l.box.centerY() / (float) H;
                    String t = l.text.replace(" ", "");
                    if (cy >= 0.72f && t.contains("发送")) chat = true;
                    if (cy >= 0.72f && (t.contains("按住") || t.contains("说话"))) voice = true;
                    if (cy < 0.30f && (t.contains("AI搜索") || t.contains("贴图")
                            || t.contains("问一问") || t.contains("搜一搜"))) sou = true;
                    if (cy <= 0.42f && (t.contains("最近在搜") || t.contains("最常使用")
                            || t.contains("聊天记录") || t.contains("取消"))) searchPage = true;
                }
                if (chat) { lastChatVoice = false; return 1; }
                if (voice) { lastChatVoice = true; return 1; }
                if (sou) return 2;
                // 只认「底部有输入栏」这一条硬证据。
                // 之前还拿"顶部有联系人名"当证据，结果搜索结果页顶部就是搜索框里的名字，
                // 被误判成已进聊天页，于是在结果页上长按，永远弹不出粘贴菜单（真机踩过）。
            }
            sleepMs(100);
        }
        return 0;
    }

    /**
     * 点某个词所在行最左边的位置。
     * 微信的长按菜单是「粘贴 拍摄输入 ⋮」挤在一行，OCR 经常读成一整行「粘贴拍摄输入」，
     * 按中心点会点到「拍摄输入」（相机识别），必须认准「粘贴」本身。
     */
    private boolean tapPaste(long ms, float minY, float maxY) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            List<Ocr.L> ls = Ocr.scan();
            int H = Ocr.lastH, W = Ocr.lastW;
            if (H > 0) {
                Ocr.L exact = null, merge = null;
                for (Ocr.L l : ls) {
                    float cy = l.box.centerY() / (float) H;
                    if (cy < minY || cy > maxY) continue;
                    String t = l.text.replace(" ", "").replace("\u00a0", "").trim();
                    if (t.equals("粘贴")) { exact = l; break; }
                    // 「粘贴 拍摄输入」这种菜单会被 OCR 合并成一行；系统和输入法也常把它写成
                    // 「粘贴:刚才复制的文字」。只要以「粘贴」开头、又不是长句子，就是那个菜单项。
                    // 真机上就是因为它带冒号被当成候选条排掉，屏幕明明有「粘贴」却报「没弹菜单」。
                    if (t.startsWith("粘贴") && t.length() <= 14) {
                        if (merge == null) merge = l;
                        continue;
                    }
                    if (t.indexOf(':') >= 0 || t.indexOf('：') >= 0) continue;  // 其它带冒号的是输入法候选条
                }
                if (exact != null) {
                    tapXY(exact.box.centerX(), exact.box.centerY());
                    return true;
                }
                if (merge != null) {
                    int x = merge.box.left + Math.max(36, (int) (W * 0.032f));
                    tapXY(x, merge.box.centerY());
                    return true;
                }
            }
            sleepMs(120);
        }
        return false;
    }

    /** 系统识屏 / 相机识别界面弹出来了就先按返回关掉，别让它在中间捣乱。 */
    private void dismissCapture() {
        // 只认「正在识别文本 / 保持手机稳定」这种系统识屏遮罩；
        // 「插入文本」是输入法自己的按钮，看到它就按返回会把微信页面退掉。
        if (ocrHasAny(new String[]{"正在识别文本", "保持手机稳定", "轻触拍照"}, 0f, 1f)) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleepMs(500);
        }
    }

    /**
     * 在 (x,y) 位置粘贴文字：剪贴板 → 长按 → 点「粘贴」→ 确认文字真的进到了顶部搜索框。
     *
     * 为什么必须确认：微信搜索页在框里没字的时候显示「最近在搜」，
     * 里面同样有「阳光男孩」这一条，点了会跳到「搜一搜」网页。
     * 如果粘贴没成功就去找结果，会一路错下去（真机踩过）。
     */
    /**
     * 直接对输入框节点下发「粘贴」（ACTION_PASTE）。
     *
     * 为什么加这条路：长按 → 等菜单 → 点「粘贴」这三步，任何一步出岔子就整条流程失败，
     * 换输入法后尤其明显（长按落在键盘上、菜单弹不出）。节点级粘贴不用长按、不用找菜单、
     * 也不看输入法脸色，一步到位，比长按快 1 秒以上，失败率也低得多。
     * 只在微信自己的窗口里找输入框（输入法窗口已被 wxRoots 排除）。
     */
    private boolean nodePaste(String text) {
        // 实测微信这两个输入框都不接受 ACTION_PASTE。试过一次不成就记住，别再每次白扫 3 秒节点树。
        if (nodePasteDead) return false;
        try {
            setClip(this, text);
            sleepMs(60);
            nodeSeen = 0;
            for (AccessibilityNodeInfo r : wxRoots()) {
                if (nodePasteIn(r, 0)) {
                    sleepMs(120);
                    return true;
                }
            }
            nodePasteDead = true;
            W("WXTEST", "节点粘贴这条路不通（已记住，本次运行不再尝试）");
        } catch (Throwable e) {
            W("WXTEST", "节点粘贴异常 " + e);
        }
        return false;
    }

    private boolean nodePasteIn(AccessibilityNodeInfo n, int d) {        // 微信节点树很大，逐个 getChild 都是跨进程调用。限深度 + 限总数，别为了一个动作扫三四百个节点。
        if (n == null || d > 18 || nodeSeen > 220) return false;
        nodeSeen++;
        try {
            boolean ed = n.isEditable();
            if (ed && n.isVisibleToUser() && n.isEnabled()) {
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                sleepMs(50);
                if (n.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    W("WXTEST", "节点粘贴成功");
                    return true;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                if (nodePasteIn(n.getChild(i), d + 1)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * 直接对输入框节点下发「长按」（ACTION_LONG_CLICK）。
     *
     * 人工长按能弹出「粘贴」，说明微信并不要求输入框先有焦点；问题出在坐标手势——
     * 模拟手势会被微信当成普通点击。节点级长按走的是同一个无障碍通道，微信处理得更像真长按，
     * 而且不看坐标、不怕键盘遮挡、不怕输入栏被顶起来。
     */
    private boolean nodeLongClick() {
        if (nodeLongDead) return false;   // 这台机微信不认节点长按，别再白扫一遍树
        nodeSeen = 0;
        try {
            for (AccessibilityNodeInfo r : wxRoots()) {
                if (nodeLongClickIn(r, 0)) return true;
            }
        } catch (Throwable e) {
            W("WXTEST", "节点长按异常 " + e);
        }
        nodeLongDead = true;
        W("WXTEST", "微信不接受节点长按，本次运行不再尝试");
        return false;
    }

    private boolean nodeLongClickIn(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 18 || nodeSeen > 220) return false;
        nodeSeen++;
        try {
            if (n.isEditable() && n.isVisibleToUser()) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    W("WXTEST", "已对输入框节点下发长按");
                    return true;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                if (nodeLongClickIn(n.getChild(i), d + 1)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * 长按前先让输入框拿到焦点。
     *
     * 微信的输入框在没焦点的时候，长按只会被当成普通点击，弹不出「粘贴」菜单（真机反复验证过：
     * 不点就长按，两次都没菜单；点一下再长按，一次就成）。
     * 但点它会把键盘顶起来、输入栏往上抬，所以要立刻把键盘收掉，等输入栏回原位再长按 ——
     * 这两步不是多余：先点是为了「让微信认这一下长按」，先收键盘是为了「别把长按落在键盘上」。
     */
    private void focusInput(int x, int y) {
        tapXY(x, y);
        sleepMs(240);
        if (imeShown()) hideKeyboard();
        sleepMs(140);
    }

    /**
     * 用内置输入法把名字/文字直接写进搜索框（IME 通道，绕开粘贴菜单）。
     * 与正文写入的区别：搜索框需要先点一下拿焦点、把我们的输入法顶出来，
     * 输入法 onStartInputView 时 commitText。写完根据顶部是否出现文字判断成败。
     * @return true=已写入；false=没写成，调用方回退长按粘贴。
     */
    private boolean pasteNameByIme(String text, int x, int y, String key) {
        if (!ImeCtl.isSupported()) return false;
        String before = ImeCtl.currentImeId(this);
        ImeBridge.setPending(text);
        boolean switched = ImeCtl.switchToOurs(this);
        if (!switched) {
            W("WXTEST", "搜索框 IME 切换失败，回退粘贴");
            ImeBridge.clear();
            return false;
        }
        try {
            // 点一下搜索框让它拿焦点、弹出我们的输入法 → onStartInputView 里 commitText。
            // 与旧版不同：不再先 hideKeyboard 收掉旧键盘——切换输入法本身会重绑输入会话，
            // 而我们的键盘只是一根细提示条，不遮挡搜索结果，收它反而多花时间。
            tapXY(x, y);
            sleepMs(260);
            // 主动补写一次：InputConnection 已绑定就立刻 commit，不必等 onStartInputView 这一次性时机。
            ImeBridge.commitNow();
            long end = SystemClock.uptimeMillis() + 2000;
            boolean seen = false;
            while (SystemClock.uptimeMillis() < end) {
                String now = editTextNow().replace(" ", "");
                if (!now.isEmpty() && (now.contains(key) || loose(now, key))) {
                    seen = true;
                    break;
                }
                // 每轮都补一次，兼容输入会话异步重绑（首次 commitNow 时 ic 还没就绪）。
                if (!ImeBridge.hasPending()) { seen = true; break; }
                ImeBridge.commitNow();
                sleepMs(180);
            }
            // 微信搜索框是自绘的，editTextNow 可能读不出；pending 已被取走即视为写入成功。
            if (!seen && !ImeBridge.hasPending()) {
                W("WXTEST", "搜索框 IME 写入后读不回执，按已写入继续");
                seen = true;
            }
            if (seen) {
                W("WXTEST", "搜索框 IME 直写成功：「" + text + "」（不收键盘，直接点结果）");
                // 关键：不 hideKeyboard、不 restore。
                // 我们自己的键盘只是细提示条，不遮挡结果；切回原输入法反而会弹出真键盘挡住结果，
                // 而 hideKeyboard 用的返回键有把搜索页退掉的风险（真机踩过）。
                // 输入法恢复统一交给主流程 send() 的 finally 兜底。
                sleepMs(100);
                return true;
            }
            W("WXTEST", "搜索框 IME 未写入，回退粘贴");
            ImeBridge.clear();
            return false;
        } finally {
            // 只在 IME 未写入（回退粘贴）时才切回原输入法；成功时不 restore，
            // 让细提示条留在原地，避免弹出原键盘遮挡，主流程结束后统一恢复。
            if (ImeBridge.hasPending()) ImeCtl.restore(this);
        }
    }

    private boolean pasteText(String text, int x, int y) {
        String key = text.replace(" ", "");
        String now = editTextNow().replace(" ", "");
        if (!now.isEmpty()) {
            if (now.contains(key) || loose(now, key)) {
                W("WXTEST", "搜索框里已经有「" + text + "」，不再重复粘贴");
                return true;
            }
            W("WXTEST", "搜索框里有残留内容「" + now + "」，先清空");
            clearEditable();
            sleepMs(150);
        }
        // ===== 优先走内置输入法直写（真机验证可绕开失效的粘贴菜单）=====
        // 联系人名字与正文一样，都改成 IME commitText 通道，不再依赖长按「粘贴」。
        if (pasteNameByIme(text, x, y, key)) return true;
        // 搜索框这条路上，节点粘贴（ACTION_FOCUS + ACTION_PASTE）在微信里从来没成功过，
        // 每次还要白扫一整棵节点树、实测白花 5 秒多。直接跳过，走长按菜单。
        // 关键（用户明确要求）：键盘只按一次返回收起来，绝不再点搜索框把它重新唤起 ——
        // 以前第 1 次无焦点节点长按必然失败，第 2 次走「点框 → 键盘弹出 → 收键盘 → 长按」，
        // 用户看到的就是「关了又开、开了又关，然后才粘贴」。现在收一次键盘后直接长按，一次到位。
        if (imeShown()) hideKeyboard();
        setClip(this, text);
        W("WXTEST", "搜索页：键盘收一次后直接长按（不点框、不重复开关）");
        // 两次尝试：手势长按（真机最可靠）→ 节点长按兜底。两者都不碰键盘、不点搜索框。
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) dismissCapture();
            boolean lp = attempt == 0 ? longPress(x, y, 950) : nodeLongClick();
            if (lp) sleepMs(280);
            if (!lp) {
                W("WXTEST", "长按没生效 @" + x + "," + y);
                continue;
            }
            boolean clicked = a11yTapText("粘贴", 900) || tapPaste(1500, 0f, 1f);
            if (!clicked) {
                if (!editTextNow().trim().isEmpty()) {
                    W("WXTEST", "没弹菜单，但搜索框已有内容，当作已粘上");
                    return true;
                }
                W("WXTEST", "长按后没等到「粘贴」菜单，第 " + (attempt + 1) + " 次。屏幕=" + ocrSample());
                sleepMs(200);
                continue;
            }
            // 点到「粘贴」就算粘上。搜索框是微信自绘的，经常读不出字，
            // 以前这里硬要读回执，读不到就判「粘贴失败」——框里明明已经有字也算失败。
            if (waitPasted(text, 900)) W("WXTEST", "粘贴成功：「" + text + "」");
            else W("WXTEST", "点过「粘贴」，搜索框没读出字，按已粘上继续");
            return true;
        }
        return false;
    }

    /**
     * 清空当前输入框。
     * 只用它擦掉上一轮残留（比如粘重了的重复内容）；正文一律走系统粘贴菜单写入，
     * 不在这里直接往框里塞字。
     */
    private boolean clearEditable() {
        for (AccessibilityNodeInfo r : wxRoots()) {
            if (clearIn(r, 0)) return true;
        }
        return false;
    }

    private boolean clearIn(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 24) return false;
        try {
            CharSequence cs = n.getText();
            String cls = n.getClassName() == null ? "" : n.getClassName().toString();
            if (cs != null && cs.length() > 0 && (n.isEditable() || cls.contains("EditText"))) {
                android.os.Bundle b = new android.os.Bundle();
                b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
                return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                if (clearIn(n.getChild(i), d + 1)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 顶部区域（搜索框那一条）里有没有「差不多」这几个字：OCR 错一两个字也算命中。 */
    private boolean topHasLoose(String key, float maxY) {
        long end = SystemClock.uptimeMillis() + 900;
        String k = key.replace(" ", "");
        int need = Math.max(1, (int) Math.ceil(k.length() * 0.6));
        while (SystemClock.uptimeMillis() < end) {
            List<Ocr.L> ls = Ocr.scan();
            int H = Ocr.lastH;
            if (H > 0) {
                for (Ocr.L l : ls) {
                    if (l.box.centerY() > H * maxY) continue;
                    String t = l.text.replace(" ", "").replace("\u00a0", "");
                    if (t.contains(k)) return true;
                    int hit = 0;
                    for (int i = 0; i < k.length(); i++) if (t.indexOf(k.charAt(i)) >= 0) hit++;
                    if (hit >= need) return true;
                }
            }
            sleepMs(100);
        }
        return false;
    }

    /**
     * 聊天页底部有没有「发送」按钮。输入框里有内容时微信才会把它换出来，
     * 所以它比"认出正文前几个字"可靠得多（真机上正文常被认成「()速度下遠度」）。
     */
    private boolean sendBtnShown() {
        List<Ocr.L> ls = Ocr.scan();
        int H = Ocr.lastH;
        if (H <= 0) return false;
        for (Ocr.L l : ls) {
            if (l.box.centerY() < H * 0.70f) continue;
            if (l.text.replace(" ", "").contains("发送")) return true;
        }
        return false;
    }

    /**
     * 收键盘：只有键盘确实在屏幕上时才发返回键（键盘开着时返回只会收键盘），
     * 发完等它真的消失，最多 3 次。
     *
     * 不能无条件发返回：键盘没开的时候，那一下会把微信搜索页直接退掉。
     * 也不能只发一次就走：换输入法后键盘弹得更慢，返回键发早了等于没发，
     * 长按就全落在键盘上，弹不出「粘贴」。
     */
    private boolean hideKeyboard() {
        for (int i = 0; i < 3; i++) {
            if (!imeShown()) return true;
            performGlobalAction(GLOBAL_ACTION_BACK);
            long end = SystemClock.uptimeMillis() + 800;
            while (SystemClock.uptimeMillis() < end) {
                if (!imeShown()) return true;
                sleepMs(100);
            }
        }
        return !imeShown();
    }

    /**
     * 微信自己的窗口（含分身的弹窗）。
     * 为什么必须挑窗口：换了输入法以后，输入法窗口里也有「粘贴」「发送」这种按钮和
     * 「粘贴：xxx」候选行，全窗口一起扫就会点到输入法的那个粘贴 ——
     * 于是「粘了一次又反复粘」，最后还报粘贴失败。输入法窗口一律不参与。
     */
    private List<AccessibilityNodeInfo> wxRoots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        List<AccessibilityNodeInfo> other = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws != null) {
                for (AccessibilityWindowInfo w : ws) {
                    if (w == null) continue;
                    try {
                        if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                    } catch (Throwable ignored) {}
                    AccessibilityNodeInfo r = null;
                    try { r = w.getRoot(); } catch (Throwable ignored) {}
                    if (r == null) continue;
                    String pkg = r.getPackageName() == null ? "" : r.getPackageName().toString();
                    if (isWxPkg(pkg)) out.add(r);
                    else other.add(r);
                }
            }
        } catch (Throwable ignored) {}
        // 微信窗口排前面；个别 ROM 把长按菜单开在系统窗口里，所以再兜一层非输入法窗口
        out.addAll(other);
        return out;
    }

    /** 深度优先找第一个「有字的输入框」，找到就停。以前把整棵树收成 List 再挑，慢得多。 */
    private String editableText(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 24) return null;
        try {
            String cls = n.getClassName() == null ? "" : n.getClassName().toString();
            if (n.isEditable() || cls.contains("EditText")) {
                CharSequence cs = n.getText();
                if (cs != null && cs.length() > 0) return cs.toString();
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                String s = editableText(n.getChild(i), d + 1);
                if (s != null) return s;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 按文字找一个可点节点，找到立刻返回（不再整棵树收集后再挑）。 */
    private AccessibilityNodeInfo findText(AccessibilityNodeInfo n, String word, int d) {
        if (n == null || d > 24) return null;
        try {
            String t = (text(n) + " " + desc(n)).replace(" ", "").trim();
            boolean hit = t.equals(word)
                    || ("粘贴".equals(word) && t.startsWith("粘贴") && t.length() <= 6)
                    || (!"粘贴".equals(word) && t.length() <= 6 && t.contains(word));
            if (hit) return n;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo r = findText(n.getChild(i), word, d + 1);
                if (r != null) return r;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 当前输入框里的文字，用无障碍直接读。
     * 换输入法、换键盘高度都不影响这一条 —— 之前靠 OCR 认正文，换输入法后就认不出来，
     * 于是反复长按重粘，最后报「粘贴失败」。
     */
    private String editTextNow() {
        for (AccessibilityNodeInfo r : wxRoots()) {
            String s = editableText(r, 0);
            if (s != null) return s;
        }
        return "";
    }

    /**
     * 无障碍直接点一个文字按钮（「粘贴」「发送」）。
     * 长按菜单是系统浮层，可能在任何窗口里，所以把所有窗口都扫一遍；
     * 点不到节点再按它自己的位置点一次。
     */
    private boolean a11yTapText(String word, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            for (AccessibilityNodeInfo r : wxRoots()) {
                AccessibilityNodeInfo n = findText(r, word, 0);
                if (n == null) continue;
                try {
                    AccessibilityNodeInfo up = n;
                    for (int i = 0; i < 3 && up != null && !up.isClickable(); i++) up = up.getParent();
                    if (up != null && up.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        W("WXTEST", "无障碍点到「" + word + "」");
                        return true;
                    }
                    Rect r2 = bounds(n);
                    if (r2.width() > 0) {
                        tapXY(r2.centerX(), r2.centerY());
                        W("WXTEST", "按位置点「" + word + "」");
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
            sleepMs(100);
        }
        return false;
    }

    /**
     * 粘完之后只观察、不再动手：输入框里有字就算成功。
     * 粘之前一定清空过，所以新出现的字只可能是刚粘进去的 —— 不再要求「逐字对上」。
     * 换了输入法以后框里读出来的字常有编码差异、也可能只进半句，硬要比对就会
     * 判成「粘贴失败」然后重粘一遍，用户看到的就是反复粘贴。
     */
    private boolean waitPasted(String probe, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        String p = probe.replace(" ", "");
        Ocr.invalidate();       // 不看上一帧的旧截图，不然刚粘上的字要等下一次刷新才看得到
        int tick = 0;
        while (SystemClock.uptimeMillis() < end) {
            String t = editTextNow().replace(" ", "");
            if (!t.isEmpty()) {
                if (p.isEmpty() || t.contains(p) || loose(t, p)) {
                    W("WXTEST", "粘贴确认：框里是「" + shorten(t, 12) + "」");
                } else {
                    W("WXTEST", "粘贴确认：框里已有 " + t.length() + " 个字（与正文不完全一致，也算粘上）");
                }
                return true;
            }
            if (ocrHasAny(new String[]{probe}, 0.50f, 1f)) return true;
            if (sendBtnShown()) return true;
            if (++tick % 4 == 0) Ocr.invalidate();
            sleepMs(80);
        }
        W("WXTEST", "粘贴没确认到，窗口=" + winDump());
        return false;
    }

    /** 排查用：这屏每个窗口的类型、包名、有没有能读到文字的输入框。 */
    private String winDump() {
        StringBuilder sb = new StringBuilder();
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws != null) {
                for (AccessibilityWindowInfo w : ws) {
                    if (w == null) continue;
                    AccessibilityNodeInfo r = null;
                    try { r = w.getRoot(); } catch (Throwable ignored) {}
                    String pkg = r == null ? "空根" : String.valueOf(r.getPackageName());
                    String ed = r == null ? "-" : (editableText(r, 0) != null ? "有字" : "无字");
                    sb.append(w.getType()).append(':').append(pkg).append('/').append(ed).append(" ");
                }
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** OCR 会认错一两个字，命中六成字符就算。 */
    private boolean loose(String got, String key) {
        if (key.isEmpty() || got.isEmpty()) return false;
        int need = Math.max(1, (int) Math.ceil(key.length() * 0.6));
        int hit = 0;
        for (int i = 0; i < key.length(); i++) if (got.indexOf(key.charAt(i)) >= 0) hit++;
        return hit >= need;
    }

    /**
     * 把「按住 说话」一次切成文字输入 —— 1.6.7 真机重写版。
     *
     * ★ 决定性真机事实（已在华为 BRE-AL80a 上用 adb 验证）：
     *   微信界面在这台机上【无障碍节点树完全读不出来】（uiautomator/app 的 wxRoots 都只有一个
     *   bounds=[0,0][0,0] 的空壳节点）。所以 1.6.4/1.6.5/1.6.6 依赖「切换到键盘」/「按住说话」
     *   节点判定的逻辑全部失效 —— 最致命的是 `if (!voiceButtonOn) return true`，节点读不到时
     *   恒=false，函数立刻谎报成功、根本没点切换键，接着长按语音按钮就开始录音 —— 用户看到"切不过去"。
     *
     * 新方案（完全不依赖无障碍节点）：
     *   · 判定语音模式：只认 OCR「按住/说话」（底部 0.86H~1H），这条在入口已长期可用；
     *   · 定位切换键：语音模式下输入栏最左的【键盘图标】，真机实测中心 x≈5.7%W、y=输入栏同高；
     *     先用 OCR 找「说话/按住」那行的左缘再往左推一点，读不到就用固定比例坐标兜底；
     *   · 确认：点一次后 OCR 轮询等「按住/说话」消失，一消失立即返回，绝不点第二下切回去。
     */
    private boolean switchVoiceToText(int W, int H, int cy) {
        voiceDiag = "OCR判定(节点在此机不可读)";

        // 调用方（入口）已经用多帧轮询确认了语音模式，这里信任它、直接执行切换。
        // 不再因单帧 OCR 没读到就 return true —— 那是动画期误判、导致"没切成"的老毛病。
        boolean voiceNow = voiceOnScreen(true);
        W("WXTEST", "切换前 OCR 语音按钮=" + voiceNow + "；底部节点快照=" + bottomNodeNames(H));

        // 切换键落点：语音栏【最左边】的键盘图标。
        // ★ 真机实测（adb tap 验证 100% 生效）：图标中心 x≈58/1020=5.7%W、y=输入栏同高(cy)。
        //   绝不再用 OCR 找「说话」文字框往左推 —— OCR 常把整行中间当框，推出去 x=242 点在了
        //   语音按钮本身，切不动。固定比例坐标在这台机（及绝大多数同布局微信）上最稳。
        int tx = Math.max(dp(16), (int) (W * 0.057f));
        int ty = cy;
        W("WXTEST", "点左下切换键 @" + tx + "," + ty + " (W=" + W + ",H=" + H + ",cy=" + cy + ")");
        tapXY(tx, ty);

        // 点一次后 OCR 轮询确认：连续两帧都读不到语音按钮才算切成（防止切换动画期单帧误判）。
        // force：点过切换键后必须重新截图，用旧缓存会误判。
        long end = SystemClock.uptimeMillis() + 2500;
        int quiet = 0;
        while (SystemClock.uptimeMillis() < end) {
            sleepMs(250);
            if (!voiceOnScreen(true)) {
                if (++quiet >= 2) {
                    W("WXTEST", "已切成文字输入（连续2帧 OCR 语音文字消失）");
                    return true;
                }
            } else {
                quiet = 0;
            }
        }
        // 第一次没成：换固定坐标再点一次（不同机型图标略偏），再确认一次。
        tx = Math.max(dp(16), (int) (W * 0.057f));
        W("WXTEST", "第一次未切成，用固定比例坐标 @" + tx + "," + cy + " 再点一次");
        tapXY(tx, cy);
        end = SystemClock.uptimeMillis() + 2500;
        quiet = 0;
        while (SystemClock.uptimeMillis() < end) {
            sleepMs(250);
            if (!voiceOnScreen(true)) {
                if (++quiet >= 2) {
                    W("WXTEST", "已切成文字输入（第二次，固定坐标）");
                    return true;
                }
            } else {
                quiet = 0;
            }
        }
        voiceDiag = "OCR仍见按住/说话；点过 " + tx + "," + cy;
        W("WXTEST", "两次点击后 OCR 仍见语音按钮，切换失败");
        return false;
    }

    /** 按【节点名称】找「切换到键盘」按钮：这是语音模式的唯一确凿标志。 */
    private AccessibilityNodeInfo keyboardSwitchNode() {
        try {
            for (AccessibilityNodeInfo r : wxRoots()) {
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                collect(r, all, 0);
                for (AccessibilityNodeInfo n : all) {
                    if (!visible(n)) continue;
                    String t = text(n), d = desc(n);
                    if (d.contains("切换到键盘") || t.contains("切换到键盘")) return n;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 底部输入栏是否还是「按住 说话」语音按钮 —— 这是语音模式的唯一可靠标志，也是本次切换成败的判据。
     * 语音按钮是微信原生控件，text/content-desc 一定带「说话」或「按住」，无障碍必读得到；
     * 切成文字输入后这个节点会消失。只看底部 0.78H 以下，避免把聊天记录里的「说话」当语音按钮。
     */
    private boolean voiceButtonOn(int H) {
        try {
            for (AccessibilityNodeInfo r : wxRoots()) {
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                collect(r, all, 0);
                for (AccessibilityNodeInfo n : all) {
                    if (!visible(n)) continue;
                    Rect b = bounds(n);
                    if (b.bottom < H * 0.78f) continue;
                    String t = text(n), d = desc(n);
                    if (t.contains("说话") || d.contains("说话")
                            || t.contains("按住") || d.contains("按住")) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 诊断：把底部输入栏一带的节点名称、可点击性、坐标串起来，便于定位真机差异。 */
    private String bottomNodeNames(int H) {
        StringBuilder sb = new StringBuilder();
        try {
            List<AccessibilityNodeInfo> pool = new ArrayList<>();
            for (AccessibilityNodeInfo r : wxRoots()) collect(r, pool, 0);
            int n = 0;
            for (AccessibilityNodeInfo x : pool) {
                Rect b = bounds(x);
                if (b.bottom < H * 0.78f || !visible(x)) continue;
                String t = text(x).trim(), d = desc(x).trim();
                if (t.isEmpty() && d.isEmpty()) continue;
                boolean ck = false;
                try { ck = x.isClickable(); } catch (Throwable ignored) {}
                if (sb.length() > 0) sb.append(" | ");
                sb.append("「").append(t.isEmpty() ? d : t).append("」")
                  .append(ck ? "(可点)" : "")
                  .append("@").append(b.centerX()).append(",").append(b.centerY());
                if (++n >= 16) break;
            }
        } catch (Throwable ignored) {}
        return sb.length() == 0 ? "(底部没读到带名称的节点)" : sb.toString();
    }

    /**
     * 用内置输入法把正文直接写进微信输入框（无障碍静默切换 + commitText）。
     *
     * 为什么能成：真机上微信把整棵无障碍节点树都藏了，ACTION_SET_TEXT 拿不到输入框；
     * 系统粘贴菜单在部分手机又失效。commitText 走的是输入法与输入框之间的
     * InputConnection 通道，两者都不依赖，跨机型可靠。
     *
     * 时序关键点：
     * 1. 先把文字 setPending，再切输入法——切换会重开输入会话，onStartInputView 才写入。
     * 2. 必须让输入框真正拿到焦点、我们的键盘弹起，onStartInputView 才会触发。
     *    微信输入框要先点一下（此时若还是语音模式，主流程前面已切成文字输入）。
     * 3. 写入后以「发送」按钮出现为准（输入框有字微信才会显示发送）。
     *
     * @return true=已写入（走输入法，不用再粘贴）；false=没写成，回退到系统粘贴。
     */
    private boolean pasteByIme(String msg, int x, int y, String probe) {
        if (!ImeCtl.isSupported()) return false;
        String before = ImeCtl.currentImeId(this);
        ImeBridge.setPending(msg);
        boolean switched = ImeCtl.switchToOurs(this);
        if (!switched) {
            W("WXTEST", "输入法切换失败，回退系统粘贴");
            ImeBridge.clear();
            return false;
        }
        try {
            // 点一下聊天输入框，让 InputConnection 绑定到它（进新会话后焦点会变）。
            // 这不是"为了弹键盘再去点框"——我们的输入法本就显示着一根细提示条，
            // 点框只是把焦点落到聊天输入框，不会弹出遮挡内容的真键盘。
            tapXY(x, y);
            sleepMs(260);
            // 主动写入：ic 已绑定就立刻 commit，不必等 onStartInputView 这一次性时机。
            ImeBridge.commitNow();
            // 等 commitText 写入：以「发送」按钮出现为准，比 OCR 认正文可靠。
            long end = SystemClock.uptimeMillis() + 2200;
            while (SystemClock.uptimeMillis() < end) {
                if (sendBtnShown()) {
                    W("WXTEST", "IME 已写入正文（发送按钮出现）");
                    return true;
                }
                // pending 被取走即说明 ic 已接过文字，再短等按钮渲染；否则继续补写。
                if (!ImeBridge.hasPending()) {
                    sleepMs(200);
                    if (sendBtnShown()) { W("WXTEST", "IME 写入后正文已就位"); return true; }
                }
                ImeBridge.commitNow();
                sleepMs(180);
            }
            W("WXTEST", "IME 路径未成功，回退系统粘贴");
            ImeBridge.clear();
            return false;
        } finally {
            // 只在 IME 未写入（回退粘贴）时才切回原输入法；成功时不 restore，
            // 让细提示条留在原地，发送完成由 send() 的 finally 统一恢复。
            if (ImeBridge.hasPending()) ImeCtl.restore(this);
        }
    }

    /**
     * 在聊天输入框那一条上粘贴消息正文。
     * 规矩：一次调用最多点一次「粘贴」。点过之后只等证据，绝不再长按 ——
     * 反复重粘会把正文叠成好几遍，用户看到的就是「粘了一串重复的」。
     *
     * @return 0 = 连「粘贴」菜单都没弹出来（没粘上）；1 = 确认粘上了；2 = 点过「粘贴」，但没看到明确证据
     */
    private int pasteMsg(String msg, int x, int y, String probe) {
        String now = editTextNow().replace(" ", "");
        if (!now.isEmpty()) {
            if (now.contains(probe.replace(" ", "")) || loose(now, probe)) {
                // 上一次其实已经粘上了，只是当时没认出来：绝不能再粘一遍
                W("WXTEST", "输入框里已经有这条消息，不再重复粘贴");
                return 1;
            }
            W("WXTEST", "输入框里有残留内容「" + now + "」，先清空");
            clearEditable();
            sleepMs(150);
        }
        // ===== 优先走内置输入法直写（无障碍静默切换 + commitText）=====
        // 真机证实微信屏蔽节点树、部分手机系统粘贴菜单失效；commitText 走输入法通道，
        // 不依赖节点、也不依赖粘贴菜单。写入成功就跳过下面整段粘贴逻辑。
        if (pasteByIme(msg, x, y, probe)) return 1;

        // 这里不做节点粘贴（ACTION_FOCUS + ACTION_PASTE）：那条路会先把焦点塞给输入框，
        // 微信一拿到焦点就把键盘顶出来，于是出现「粘贴完键盘又弹起来、再被收掉」。
        // 用户要的就是人工那一套：不动键盘，直接长按编辑框弹「粘贴」。
        // 只把剪贴板换成消息正文——长按时剪贴板里必须有这条，「粘贴」这一项才会出现。
        setClip(this, msg);
        sleepMs(100);
        // ===== 用户明确要求的那一版：直接长按编辑框 =====
        // 不点它、不为了拿焦点去把键盘顶出来、也不按返回去收键盘。
        // 唯一允许的键盘动作是「本来就开着」时收掉 —— 否则长按会落在键盘上。
        if (imeShown()) {
            hideKeyboard();
            sleepMs(150);
        }
        boolean lp = nodeLongClick();
        if (!lp) {
            W("WXTEST", "节点长按下发不了，改坐标手势（不点输入框）");
            lp = longPress(x, y, 950);
        }
        if (lp) {
            // 手势是异步的，等它按满再去找菜单，别在刚按下就去判「没弹」
            sleepMs(300);
            boolean clicked = a11yTapText("粘贴", 900) || tapPaste(1600, 0f, 1f);
            if (!clicked) {
                // 还是没菜单：再长按一次（同样不点输入框、不碰键盘）
                W("WXTEST", "第一次长按没弹出菜单，再长按一次");
                lp = longPress(x, y, 1000);
                if (lp) {
                    sleepMs(320);
                    clicked = a11yTapText("粘贴", 900) || tapPaste(1600, 0f, 1f);
                }
            }
            if (clicked) {
                // 点过「粘贴」就算粘上：会话输入框读不出字，硬要读回执就会误判成
                // 「粘贴失败」然后重粘一遍，那正是反复粘贴的来源。
                W("WXTEST", "已点「粘贴」，按已粘上处理");
                // 等微信把文字画进输入框，右侧按钮变成「发送」再往下走
                sleepMs(450);
                return 1;
            }
            if (!editTextNow().trim().isEmpty()) {
                W("WXTEST", "没弹菜单，但输入框已有内容，当作已粘上");
                return 1;
            }
            W("WXTEST", "聊天页长按两次都没弹出「粘贴」菜单。屏幕=" + ocrSample());
            return 0;
        }
        W("WXTEST", "聊天页长按下发失败 @" + x + "," + y);
        return 0;
    }

    /** 主流程：搜索框找人 → 粘贴消息 → 发送。 */
    private Result runOcr(String contact, String msg, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + Math.max(timeoutMs, 45000L);
        StringBuilder dg = new StringBuilder();
        // 日志在 send() 里、preOpen 之前就清过了，这里再清会把「打开微信花了多久」的记录抹掉
        W("WXTEST", "== 开始发送：联系人=" + contact + " 消息=" + msg);

        // 1) 打开搜索页。首页右上角放大镜没有文字，只能按比例点（0.81W, 0.074H）；
        //    进没进搜索页用文字证据判断：搜索框提示词 / 最近在搜 / 最常使用 / 取消。
        long t0 = SystemClock.uptimeMillis();
        int W = realW(), H = realH();

        // 0) 先看现在是不是已经停在这个联系人的聊天页：是的话直接输入，不用再搜一遍。
        //    用户提过的傻行为——明明已经开着和「阳光男孩」的对话框，还退出去重新搜索。
        boolean inChat = false;
        boolean alreadyHere = chatWith(contact);
        if (alreadyHere) {
            inChat = true;
            dg.append("已在会话；");
            W("WXTEST", "已经停在与「" + contact + "」的聊天页，跳过搜索（+ "
                    + (SystemClock.uptimeMillis() - t0) + "ms）");
        }

        int bx, by;
        if (inChat) {
            bx = (int) (W * 0.35f);
            by = (int) (H * 0.089f);
        } else {
        // 0.5) 四个一级 tab（微信/通讯录/发现/我）里，只有「微信」首页右上角才是搜索放大镜：
        //      停在通讯录时右上角往往是「+」，点下去弹出的是菜单，整条流程就歪了。
        //      所以不管当前类名是不是 LauncherUI（四个 tab 都是这个类名，靠它区分不出在哪个 tab），
        //      都要用屏幕证据确认顶部是不是「微信」两个字，不是就先点底部最左的「微信」tab 回首页。
        //      已经停在这个联系人的聊天页时不用管，后面直接进会话。
        if (!onWxChatTab()) {
            W("WXTEST", "不在「微信」首页 tab → 先切回首页再找搜索");
            tapWxTab();
            sleepMs(450);
            Ocr.invalidate();
            if (!onWxChatTab()) {           // 第一刀没切过去（OCR 没认出来或没点上）：再补一刀
                W("WXTEST", "还没切回首页 tab，再点一次");
                tapWxTab();
                sleepMs(450);
                Ocr.invalidate();
            }
        }

        // 1) 打开搜索页。首页右上角放大镜没有文字，只能按比例点（0.81W, 0.074H）；
        //    进没进搜索页用文字证据判断：搜索框提示词 / 最近在搜 / 最常使用 / 取消。
        // 提速要点：点完右上角放大镜不再等文字证据，固定等 420ms 直接往下走。
        // preOpen 已经保证停在微信首页，首页右上角就是放大镜，点下去必进搜索页。
        // 万一真没进去，后面粘贴会失败，会带着证据返回，不会点错地方。
        tapXY((int) (W * 0.81f), (int) (H * 0.074f));
        sleepMs(420);
        dg.append("进搜索页；");
        W("WXTEST", "进搜索页（+ " + (SystemClock.uptimeMillis() - t0) + "ms）");

        // 2) 搜索框输入名字。用我们自己的输入法 commitText 直写——它的视图只是一根细提示条，
        //    不遮挡搜索结果，所以写入前后都不收键盘，写完直接点结果。
        //    旧版在这里先 hideKeyboard（返回键），真机上多次把搜索页直接退掉，已废弃。
        int[] box = searchBoxPoint(W, H);
        bx = box[0];
        by = box[1];
        W("WXTEST", "搜索框落点 " + bx + "," + by);
        boolean pasted = pasteText(contact, bx, by);
        if (!pasted && !onSearchPage()) {
            // 首轮若不在搜索页（点击放大镜没生效等），重新进一次再写。
            // 不再收键盘：我们的细提示条不挡结果，收它反而可能退掉搜索页。
            W("WXTEST", "首轮不在搜索页，重新进一次");
            tapXY((int) (W * 0.81f), (int) (H * 0.074f));
            sleepMs(450);
            pasted = pasteText(contact, bx, by);
        }
        if (!pasted) {
            return new Result(BLOCKED, "「" + contact + "」没能粘进微信搜索框：长按后没弹出「粘贴」菜单。"
                    + "请让用户看一眼手机，确认微信停在首页、搜索框是空的，再说一次。" + dg);
        }
        dg.append("粘贴名字；");
        W("WXTEST", "名字已进搜索框（+ " + (SystemClock.uptimeMillis() - t0) + "ms）");

        // 3) 粘贴完就安静等结果：绝对不点「搜索」按钮，微信自己会列出联系人
        List<Ocr.L> cands = waitResult(contact, by, 2600);
        if (cands.isEmpty() && inSouYiSou()) {
            // 已经跑到「搜一搜」网页了：退回搜索页再看一次
            W("WXTEST", "不小心进了搜一搜，退回搜索页");
            performGlobalAction(GLOBAL_ACTION_BACK);
            Ocr.invalidate();
            sleepMs(800);
            cands = waitResult(contact, by, 2000);
        }
        if (cands.isEmpty()) {
            W("WXTEST", "没等到联系人。屏幕=" + ocrSample());
            return new Result(NO_MATCH, "搜到「" + contact + "」这个名字，但结果里没有对应的联系人/聊天。"
                    + "请让用户确认这个备注名，或者先加为好友。" + dg);
        }

        // 4) 点联系人。一次识别同时判断「进会话了」还是「掉到搜一搜网页了」，别来回空等
        for (Ocr.L c : cands) {
            W("WXTEST", "点候选：" + c.text + " @" + c.box.centerX() + "," + c.box.centerY());
            lastTapContact = contact;
            sleepMs(120);   // 结果列表可能还在刷新，点之前让渲染稳住
            tapXY(c.box.centerX(), c.box.centerY());
            int kind = afterTapKind();
            if (kind == 1) { inChat = true; break; }
            if (kind == 2) {
                W("WXTEST", "这个候选是网络搜索，退回");
                performGlobalAction(GLOBAL_ACTION_BACK);
                Ocr.invalidate();
                sleepMs(500);
                continue;
            }
            // kind == 0：这一下没进聊天页（比点空了），换下一个候选再试，别硬往下走
            W("WXTEST", "点了这个候选没进会话，换下一个");
        }
        if (!inChat) {
            return new Result(BLOCKED, "只点到了网络搜索结果，没进去聊天页。" + dg
                    + "屏幕：" + ocrSample());
        }
        }
        dg.append("进会话；");
        W("WXTEST", "进会话（+ " + (SystemClock.uptimeMillis() - t0) + "ms）语音模式=" + lastChatVoice);

        // 5) 输入栏位置：实测 91.4%H、0.45W 是能稳定弹出「粘贴」菜单的落点（94.5% 偏低，
        //    落在输入框下方的图标条上，两次长按都没反应）。
        int cx = (int) (W * 0.45f);
        int cy = (int) (H * 0.914f);
        // 6) 这不是文字输入框，而是「按住 说话」：切成文字输入。
        //    必须在长按之前做——对着语音按钮长按只会开始录音。
        //    判定语音模式以「底部还有没有语音按钮文字」为准（无障碍节点文字，必读得到），
        //    OCR 和「切换到键盘」节点只作辅助，避免 OCR 漏认导致切换根本不触发。
        // ★ 真机实测（华为机）：刚点进会话 130ms 就判定时，OCR/节点读到的还是
        //   「返回/主屏幕/最近运行的应用」系统导航栏（界面还在切换动画里），
        //   于是把语音模式误判成文字模式 → 不切换 → 长按语音键开始录音。
        //   修复：轮询等待聊天界面渲染稳定（最多 2.5 秒），期间任一次 OCR 读到
        //   「按住/说话」就确认语音模式，立即跳出；不再用动画过渡期的单帧下结论。
        sleepMs(350);   // 先给切换动画一个基础时间
        boolean voiceMode = false;
        for (int k = 0; k < 6; k++) {
            if (voiceOnScreen(true)) { voiceMode = true; break; }   // force 重新截图
            sleepMs(350);
        }
        // 节点判定 / afterTapKind 的缓存结果作为兜底（interface 上二者可能比 OCR 早读到）
        if (!voiceMode) voiceMode = voiceButtonOn(H) || lastChatVoice;
        W("WXTEST", "进会话语音判定 voiceMode=" + voiceMode + " lastChatVoice=" + lastChatVoice);
        if (voiceMode) {
            W("WXTEST", "这个会话是语音输入，按「切换到键盘」切成文字输入");
            boolean switched = switchVoiceToText(W, H, cy);
            Ocr.invalidate();
            if (switched) {
                dg.append("切文字输入；");
                lastChatVoice = false;
            } else {
                // 没切成文字输入就别再长按语音按钮（只会开始录音），如实报出让用户目视确认
                // 带上真机节点快照，便于开发者一眼定位机型差异
                return new Result(BLOCKED, "这个会话底部是「按住 说话」语音输入，没能切换到文字输入，消息没发出去。"
                        + "请看一下手机：微信输入框左下角应有一个「切换到键盘」的小按钮，点它一下变成文字输入框后，再说一次。"
                        + (voiceDiag.isEmpty() ? "" : "【诊断：底部读到 " + voiceDiag + "】") + dg);
            }
        }

        // 7) 正文写入。优先走内置输入法 commitText——和我们自己的细提示条键盘配合，
        //    不收键盘、直接写；只有 IME 失败回退到长按粘贴时，pasteMsg 内部才会收键盘。
        //    旧版在这里无条件 hideKeyboard（返回键），会和搜索页那次一样多此一举。
        W("WXTEST", "输入栏落点 " + cx + "," + cy);
        String probe = msg.length() > 6 ? msg.substring(0, 6) : msg;
        int pasteState = pasteMsg(msg, cx, cy, probe);
        W("WXTEST", "粘贴结果=" + pasteState + "（+ " + (SystemClock.uptimeMillis() - t0) + "ms）");
        if (pasteState == 0) {
            // 切换已在前面一次做到位并当场确认；这里不再盲点第二次切换键。
            // 真还失败，就把屏幕证据如实报出来，而不是反复长按拖时间。
            W("WXTEST", "粘贴没成功，底部=" + (ocrHas("按住", 0.86f, 1f) || ocrHas("说话", 0.86f, 1f)
                    ? "仍是按住说话" : "文字输入") + "；屏幕=" + ocrSample());
            return new Result(BLOCKED, "会话里没能把消息粘进输入框：长按后没弹出「粘贴」菜单。"
                    + "请让用户看一眼手机，确认微信停在这个人的聊天页、底部是文字输入框，再说一次。" + dg);
        }
        dg.append(pasteState == 1 ? "粘贴消息；" : "粘贴消息(未验证)；");

        // 8) 点发送：只点一次。点过以后无论看没看到，都不再点第二下（防刷屏）
        //    先走无障碍点「发送」（换输入法也不认错），点不到再按位置点。
        long ts = SystemClock.uptimeMillis();
        // 微信的「发送」是自绘按钮，无障碍里通常没有这两个字的节点，找它基本白等；
        // 只给 350ms 试一下（有的版本确实有），没有就按位置点，别在这白花 0.9 秒。
        boolean sent = a11yTapText("发送", 350);
        // 点过「粘贴」就按位置补一下：无障碍有时读不到微信那个「发送」按钮（它不是文字而是图），
        // 以前只在「已验证粘上」时才补，结果框里明明有字却卡在「没找到发送按钮」。
        if (!sent && pasteState >= 1) {
            int sx = (int) (W * 0.92f);
            W("WXTEST", "按位置点发送按钮 @" + sx + "," + cy);
            sent = tapXY(sx, cy);
        }
        if (!sent) sent = ocrTapIn("发送", 1200, 0.70f, 1f);
        if (!sent) {
            return new Result(BLOCKED, "粘贴后没找到「发送」按钮。" + dg
                    + "屏幕：" + ocrSample());
        }
        markSent(this, contact, msg);
        dg.append("点发送；");
        W("WXTEST", "点了发送（+ " + (SystemClock.uptimeMillis() - ts) + "ms）");

        // 9) 确认：输入框被清空（无障碍直读，最准），或者认出这条正文，都说明发出去了
        boolean hadText = !editTextNow().trim().isEmpty();
        long end = SystemClock.uptimeMillis() + 1400;
        boolean seen = false;
        while (SystemClock.uptimeMillis() < end) {
            if (hadText && editTextNow().trim().isEmpty()) { seen = true; break; }
            boolean probeHit = false, btnGone = true;
            List<Ocr.L> ls = Ocr.scan();
            int h2 = Ocr.lastH;
            if (h2 > 0) {
                for (Ocr.L l : ls) {
                    String t = l.text.replace(" ", "");
                    if (t.contains(probe) || loose(t, probe)) probeHit = true;
                    if (l.box.centerY() > h2 * 0.70f && t.contains("发送")) btnGone = false;
                }
                if (probeHit || (sent && btnGone)) { seen = true; break; }
            }
            sleepMs(100);
        }
        if (seen) {
            long cost = SystemClock.uptimeMillis() - t0;
            W("WXTEST", "== 成功：" + dg + " 总耗时 " + cost + "ms");
            // 发完把微信收拾回首页。不变量：微信在前台的一级 tab 层绝不按返回键
            // （在首页按返回会退到桌面，这就是之前「返没了/过头」的根因）。
            goHomeAfterSend();
            return new Result(OK, "已在微信里给「" + contact + "」发送：" + msg + "（" + dg + "用时 "
                    + String.format(Locale.CHINA, "%.1f", cost / 1000f) + " 秒）");
        }
        W("WXTEST", "== 点了发送但没看到证据：" + dg + " 屏幕=" + ocrSample());
        return new Result(OK_UNSURE, "点了发送，但 2 秒内没在会话里看到这条消息。"
                + "请让用户瞄一眼屏幕确认是否已经发出——已经点过发送了，不要再让我重发。");
    }

    /**
     * 发完消息后把微信收尾到首页（底部「微信」tab 那一层）。
     *
     * 不变量（用户要求「任何界面都能回、又不能过头」的核心）：
     *   只要微信还在前台、且已经处在一级 tab 层，就绝不按返回键——
     *   在微信首页按返回会直接退到桌面、甚至关掉微信，这正是之前「返没了」的根因。
     *   只有确认还在更深的页面（聊天页/详细资料/搜索页）才按返回，且每步重新判定。
     *
     * 判定顺序很关键：
     *   1. 先认「微信」首页 tab（顶部是「微信」二字）→ 直接完成，绝不动。
     *   2. 再认一级 tab 层（LauncherUI 或底部 tab 栏）→ 点最左「微信」tab，不按返回。
     *   3. 都不满足且微信仍在前台 → 一定还在深层页，按一次返回，回到第 1 步重新判。
     *   4. 微信不在前台 → 停止，不再动（绝不拉 HOME、绝不杀进程）。
     */
    private void goHomeAfterSend() {
        try {
            if (!wxFront()) { W("WXTEST", "发送后微信不在前台，不收尾"); return; }
            for (int i = 0; i < 8; i++) {
                if (!wxFront()) { W("WXTEST", "收尾时微信退到后台，停止"); return; }
                if (imeShown()) { closeKeyboard(); sleepMs(160); continue; }
                // 1) 已经在「微信」首页 tab：完成
                if (onWxChatTab()) { W("WXTEST", "发送后已停在微信首页 tab"); return; }
                // 2) 一级 tab 层但不在「微信」tab（通讯录/发现/我）：点 tab，绝不按返回
                if (onWxLauncher()) {
                    W("WXTEST", "发送后在一级 tab → 点「微信」tab");
                    tapWxTab();
                    sleepMs(450);
                    continue;
                }
                // 3) 深层页（会话/搜一搜/详细资料）：按一次返回，下一轮重新判定
                W("WXTEST", "发送后在深层页 → 按一次返回（第 " + (i + 1) + " 次）");
                performGlobalAction(GLOBAL_ACTION_BACK);
                sleepMs(430);
            }
            W("WXTEST", "发送后收尾：已尽力回首页，当前屏幕=" + ocrSample());
        } catch (Throwable ignored) {}
    }

    /** 测试入口：把当前微信界面收尾回首页，返回结果描述。 */
    public static String testGoHome(Context c) {
        if (I == null) return "无障碍服务未连接";
        String before = I.curCls;
        I.goHomeAfterSend();
        return "起点 curCls=" + before + " 终点 curCls=" + I.curCls
                + " 微信前台=" + I.wxFront() + " 首页tab=" + I.onWxChatTab()
                + " 屏幕=" + I.ocrSample();
    }

    /**
     * 真机验证输入法三步：切换 → commitText 写入 → 切回。
     * 只验证输入法本身，不碰微信发送流程。--es tool ime --es m "测试文字"
     */
    public static String testIme(Context c, String text) {
        if (I == null) return "无障碍服务未连接";
        if (!ImeCtl.isSupported()) return "API " + android.os.Build.VERSION.SDK_INT + " < 28，不支持无障碍切输入法";
        String before = ImeCtl.currentImeId(c);
        String pkg = c.getPackageName();
        String cls = Ime.class.getName();
        String ours = pkg + "/" + (cls.startsWith(pkg + ".") ? cls.substring(pkg.length()) : cls);
        StringBuilder sb = new StringBuilder();
        sb.append("切换前=").append(before).append("  ");
        sb.append("内置已启用=").append(ImeCtl.isOursEnabled(c)).append("  ");
        ImeBridge.setPending(text == null ? "IME测试123" : text);
        boolean sw = ImeCtl.switchToOurs(I);
        sb.append("切到内置=").append(sw).append("  ");
        sb.append("切换后=").append(ImeCtl.currentImeId(c)).append("  ");
        sb.append("是否我们的=").append(ours.equals(ImeCtl.currentImeId(c)));
        // 不在这里 restore：让测试者看一眼键盘有没有弹、文字有没有写入；
        // 需要切回时单独发 --es tool imeback
        return sb.toString();
    }

    /** 输入法切回原样：--es tool imeback */
    public static String testImeBack(Context c) {
        if (I == null) return "无障碍服务未连接";
        ImeCtl.restore(I);
        return "切回后=" + ImeCtl.currentImeId(c);
    }

    /** 排查用：把这一屏前 15 行文字拼成一行打进日志。 */
    private String ocrSample() {
        List<Ocr.L> ls = Ocr.scan();
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (Ocr.L l : ls) {
            if (i++ >= 15) break;
            sb.append(l.text).append(" | ");
        }
        return sb.toString();
    }

    private int dispW() {        try {
            return getResources().getDisplayMetrics().widthPixels;
        } catch (Throwable e) {
            return 1080;
        }
    }

    /**
     * 真实屏幕高（含状态栏、导航条）。insets 生效后 getDisplayMetrics().heightPixels 只有 2034，
     * 而截图和手势坐标都是 2250 的那套；差 200 多像素，按比例算出来的落点会整体偏上，点不到东西。
     */
    private int realH() {
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
                if (dm.heightPixels > 0) return dm.heightPixels;
            }
        } catch (Throwable ignored) {}
        return Math.max(dispH(), Ocr.lastH);
    }

    private int realW() {
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
                if (dm.widthPixels > 0) return dm.widthPixels;
            }
        } catch (Throwable ignored) {}
        return Math.max(dispW(), Ocr.lastW);
    }

    private int dispH() {
        try {
            return getResources().getDisplayMetrics().heightPixels;
        } catch (Throwable e) {
            return 1920;
        }
    }

    private static String screenProblem(Context c) {        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                return "手机屏幕现在是熄灭的，微信没法在上面点。请让用户先点亮屏幕，再说一次。";
            }
            KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                return "手机还锁着，请让用户先解锁，再说一次。";
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 失败时附一句现场情况，方便用户（或下一次）判断到底卡在哪。 */
    private static String tail(Job j) {
        StringBuilder sb = new StringBuilder();
        if (!j.diag.isEmpty()) {
            sb.append("过程记录：");
            for (int i = 0; i < j.diag.size(); i++) {
                if (i > 0) sb.append(" → ");
                sb.append(j.diag.get(i));
            }
        }
        return sb.toString();
    }

    private void begin(final Job j) {
        h.post(() -> {
            job = j;
            List<Variant> vs = variants(this);
            Variant v = null;
            for (Variant x : vs) if (x.pkg.equals(j.pkg)) { v = x; break; }
            if (v == null) v = vs.isEmpty() ? null : vs.get(0);
            if (v == null) {
                complete(j, BLOCKED, "这台手机没装微信。");
                return;
            }
            j.note("准备打开 " + v.label);
            // 已经在前台就别再起一次：分身机上再 launch 一次会弹「使用以下方式打开」，
            // 把界面顶掉，之后一直等不到微信窗口（真机踩过）。
            if (!wxFront() && !launch(this, v)) {
                complete(j, BLOCKED, "没能把微信拉到前台：系统拦住了后台启动界面。"
                        + "请让用户在「小智MCP控制台」→ 设置 → 后台保活 里打开「后台弹出界面」，再说一次。");
                return;
            }
            h.postDelayed(this::tick, 600);
        });
    }

    private void abort(Job j) {
        complete(j, TIMEOUT, "微信操作被中止（没能在规定时间内完成）。");
    }

    private static void complete(Job j, int code, String text) {
        if (j.done) return;
        j.code = code;
        j.text = text;
        j.done = true;
        synchronized (j) {
            j.notifyAll();
        }
    }

    private static String stepName(int step) {
        switch (step) {
            case S_WAIT: return "打开微信";
            case S_SEARCH: return "点右上角搜索";
            case S_TYPE: return "输入联系人名字";
            case S_PICK: return "点搜索结果";
            case S_ENTER: return "进入聊天会话";
            case S_INPUT: return "输入要发的内容";
            case S_SEND: return "点发送";
            default: return "确认已发出";
        }
    }

    // ============================ 主循环 ============================

    private void tick() {
        final Job j = job;
        if (j == null || j.done) {
            job = null;
            return;
        }
        final long now = SystemClock.uptimeMillis();
        if (now > j.deadline) {
            complete(j, TIMEOUT, "微信操作超时，停在第 " + (j.step + 1) + " 步（" + stepName(j.step)
                    + "）。请让用户看一眼手机屏幕，确认微信没有被别的窗口挡住，再试一次。"
                    + tail(j));
            return;
        }

        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable ignored) {}
        if (root == null) {
            // 拿不到窗口不能无限等——真机上这就是「点了没反应」的典型表现
            if (++j.nullRoot > 14) {
                complete(j, BLOCKED, "读不到当前屏幕内容（无障碍没拿到窗口）。"
                        + "请让用户到系统设置 → 无障碍，把「小智控制台·微信自动操作」关掉再打开一次，然后再试。");
                return;
            }
            h.postDelayed(this::tick, 400);
            return;
        }
        j.nullRoot = 0;

        int W = 1080, H = 1920;
        try {
            W = getResources().getDisplayMetrics().widthPixels;
            H = getResources().getDisplayMetrics().heightPixels;
        } catch (Throwable ignored) {}

        boolean advanced = false;
        try {
            // 微信被挤到后台（按了返回、来了通知、别的应用抢了前台）就重新拉回来，
            // 不然会对着桌面/别的应用乱点。
            if (j.step != S_WAIT && !isWxPkg(pkgOf(root))) {
                if (j.backs < 2) {
                    j.backs++;
                    j.note("微信不在前台了，重新拉起");
                    Launch.go(this, launchIntent(j));
                    h.postDelayed(this::tick, 700);
                    return;
                }
                complete(j, BLOCKED, "操作过程中微信被挤到后台了（可能来了通知或者被别的应用抢了前台）。"
                        + "请让用户再试一次，操作时先别切到别的应用。" + tail(j));
                return;
            }
            switch (j.step) {
                case S_WAIT: advanced = stepWait(j, root, W, H, now); break;
                case S_SEARCH: advanced = stepSearch(j, root, W, H, now); break;
                case S_TYPE: advanced = stepType(j, root, H, now); break;
                case S_PICK: advanced = stepPick(j, root, H, now); break;
                case S_ENTER: advanced = stepEnter(j, root, W, H, now); break;
                case S_INPUT: advanced = stepInput(j, root, W, H, now); break;
                case S_SEND: advanced = stepSend(j, root, W, H, now); break;
                default: advanced = stepConfirm(j, root, now); break;
            }
        } catch (Throwable e) {
            j.note("异常:" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }

        if (advanced) {
            j.tries = 0;
            j.lastAct = 0;
        }
        if (j.done) return;
        h.postDelayed(this::tick, advanced ? 550 : 420);
    }

    private boolean go(Job j, int step, long now) {
        j.step = step;
        j.stepStart = now;
        j.tries = 0;
        j.typed = false;
        j.msgTyped = false;
        j.retapped = false;
        j.ocrRect = null;
        return true;
    }

    /** 到点才允许下一次动作，避免狂点。 */
    private boolean due(Job j, long now, long every) {
        if (now - j.lastAct < every) return false;
        j.lastAct = now;
        return true;
    }

    // ---------- 0 等微信起来 ----------

    private boolean stepWait(Job j, AccessibilityNodeInfo root, int W, int H, long now) {
        String pkg = pkgOf(root);
        if (isWxPkg(pkg) && countNodes(root) > 3) {
            j.note("微信已在前台");
            return go(j, S_SEARCH, now);
        }
        // 装了「应用分身」的手机（华为/小米等）会有两个同名微信入口，
        // 显式启动也会被系统拦成「使用以下方式打开」选择器。这里直接点第 1 个微信。
        if (chooserPick(j, root, now)) return false;
        if (now - j.stepStart > 4500 && j.backs == 0) {
            // 可能是从别的界面切回来的，重拉一次
            j.backs = 1;
            j.note("重新拉起微信");
            Launch.go(this, launchIntent(j));
            return false;
        }
        if (now - j.stepStart > 11000) {
            complete(j, BLOCKED, "微信没能到前台：屏幕上现在是「" + labelOf(this, pkg) + "」。"
                    + (chooserShown() ? "这是系统的「使用以下方式打开」选择器，请让用户手动点一次微信，"
                    + "或者下次直接说「发微信1」。"
                    : "请让用户到「小智MCP控制台」→ 设置 → 后台保活，把「后台弹出界面」打开后重试。")
                    + tail(j));
            return false;
        }
        return false;
    }

    /**
     * 装了「应用分身」的手机（华为/小米/OPPO 都有）会把两个同名微信入口摆到系统选择器里，
     * 连显式 ComponentName 启动都会被拦成「使用以下方式打开」。
     * 这里认出这一屏，按 whichIdx 点对应的「微信」；返回 true 表示这屏由这里接管。
     */
    private boolean chooserPick(Job j, AccessibilityNodeInfo root, long now) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all, 0);
        boolean chooser = false;
        for (AccessibilityNodeInfo n : all) {
            if (text(n).contains("使用以下方式打开")) {
                chooser = true;
                break;
            }
        }
        if (!chooser) return false;
        // 这屏归选择器管，别让 stepWait 的「重拉微信」把选择器再弹一遍
        j.stepStart = now;
        if (j.chooserTries >= 3) {
            complete(j, BLOCKED, "手机上装了微信分身，系统一直弹「使用以下方式打开」。"
                    + "自动点「微信」没进去，请让用户先手动打开一次微信，再让我发。" + tail(j));
            return true;
        }
        if (!due(j, now, 1200)) return true;

        // 候选条目：文字都是「微信」，分身那条的 content-desc 是「微信分身」
        List<AccessibilityNodeInfo> items = new ArrayList<>();
        List<Integer> lefts = new ArrayList<>();
        for (AccessibilityNodeInfo n : all) {
            String t = text(n).trim(), d = desc(n).trim();
            if (t.isEmpty() && d.isEmpty()) continue;
            if (!(t.equals("微信") || d.startsWith("微信"))) continue;
            if (t.contains("使用以下方式")) continue;
            Rect r = bounds(n);
            if (r.width() <= 0 || r.height() <= 0) continue;
            boolean dup = false;
            for (int l : lefts) if (Math.abs(l - r.left) < 30) { dup = true; break; }
            if (dup) continue;
            lefts.add(r.left);
            items.add(n);
        }
        if (items.isEmpty()) return true;
        // 按屏幕从左到右排：第 1 个通常是微信本体，第 2 个是分身
        for (int a = 0; a < items.size(); a++)
            for (int b = a + 1; b < items.size(); b++)
                if (bounds(items.get(b)).left < bounds(items.get(a)).left) {
                    AccessibilityNodeInfo tmp = items.get(a);
                    items.set(a, items.get(b));
                    items.set(b, tmp);
                }

        AccessibilityNodeInfo target = items.get(Math.max(0, Math.min(j.whichIdx, items.size() - 1)));
        Rect r = bounds(target);
        j.chooserTries++;
        // 选择器条目 clickable=false，ACTION_CLICK 不会生效，必须按坐标点
        tapXY(r.centerX(), r.centerY());
        j.note("系统让选打开方式，点了第 " + (Math.min(j.whichIdx, items.size() - 1) + 1)
                + " 个「" + (desc(target).isEmpty() ? text(target) : desc(target)) + "」");
        return true;
    }

    private Intent launchIntent(Job j) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(new ComponentName(j.pkg, j.activity));
        i.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return i;
    }

    // ---------- 1 点搜索 ----------

    private boolean stepSearch(Job j, AccessibilityNodeInfo root, int W, int H, long now) {
        // 已经在搜索页：顶部出现输入框
        if (topEditable(root, H) != null) {
            j.note("搜索页已打开");
            return go(j, S_TYPE, now);
        }
        if (!due(j, now, 800)) return false;
        // 停在别的一级 tab（通讯录/发现/我）时，右上角往往不是搜索（通讯录是「+」），
        // 按坐标点会弹菜单把流程带歪。先用屏幕证据确认在不在「微信」首页 tab，
        // 不在就点底部最左的「微信」tab 切回首页，再找搜索入口。
        if (!onSearchPage() && onWxLauncher() && !onWxChatTab()) {
            tapWxTab();
            j.note("不在首页 tab，先切回首页");
            return false;
        }
        AccessibilityNodeInfo s = searchEntry(root, W, H);
        if (s != null) {
            tapNode(s, j.tries % 3 == 2);
            j.note("点搜索");
        } else if (now - j.stepStart > 2600) {
            // 微信首页顶栏的搜索：节点找不到就按坐标点（右上角放大镜/顶部搜索框都覆盖）
            int y = topBarY(root, H);
            tapXY((int) (W * 0.90f), y);
            j.note("按坐标点右上角");
        }
        if (now - j.stepStart > 9000) {
            if (j.backs < 2) {
                j.backs++;
                j.note("返回一层再找");
                performGlobalAction(GLOBAL_ACTION_BACK);
                j.stepStart = now;
                return false;
            }
            complete(j, BLOCKED, "打不开微信的搜索：界面上没找到搜索入口。"
                    + "可能是微信版本差异，或者停在了某个弹窗里。请让用户看一眼手机。" + tail(j));
        }
        return false;
    }

    // ---------- 2 输入联系人 ----------

    private boolean stepType(Job j, AccessibilityNodeInfo root, int H, long now) {
        AccessibilityNodeInfo ed = findEditable(root);
        if (ed == null) {
            if (now - j.stepStart > 3500) {
                j.note("搜索框没出现，重新点搜索");
                j.step = S_SEARCH;
                j.stepStart = now;
                j.tries = 0;
            }
            return false;
        }
        String cur = text(ed);
        if (cur.contains(j.contact)) {
            j.note("已输入联系人");
            return go(j, S_PICK, now);
        }
        if (!j.typed) {
            j.typed = true;
            j.typedAt = now;
            if (!setText(ed, j.contact, now - j.stepStart < 2000)) {
                j.typed = false;
            }
            return false;
        }
        if (now - j.typedAt > 1100) {
            // 输入没生效：再试一次（这次用粘贴）
            j.typedAt = now;
            setText(ed, j.contact, false);
        }
        if (now - j.stepStart > 7000) {
            complete(j, BLOCKED, "微信的搜索框接不住输入的文字。"
                    + "请让用户看一眼手机：如果弹出了别的窗口挡住搜索框，先关掉它再试。" + tail(j));
        }
        return false;
    }

    // ---------- 3 点搜索结果 ----------

    private boolean stepPick(Job j, AccessibilityNodeInfo root, int H, long now) {
        AccessibilityNodeInfo hit = pickContact(root, j.contact, H);
        if (hit != null) {
            if (!due(j, now, 250)) return false;
            tapNode(hit, j.tries % 3 == 2);
            j.note("点联系人「" + text(hit).trim() + "」");
            // 点完就交给下一步去确认页面变没变；没变它会在搜索页再点一次
            return go(j, S_ENTER, now);
        }

        // 节点里找不到就用离线 OCR 兜底（微信有些列表项不给文字）
        if (!j.ocrRunning && now - j.lastOcr > 2600) {
            j.lastOcr = now;
            j.ocrRunning = true;
            final Job jj = j;
            new Thread(() -> {
                Rect r = Ocr.find(jj.contact);
                h.post(() -> {
                    jj.ocrRunning = false;
                    if (r != null && !jj.done) {
                        jj.ocrRect = r;
                        jj.note("OCR 找到联系人坐标");
                    }
                });
            }, "wx-ocr").start();
        }
        if (j.ocrRect != null) {
            Rect r = j.ocrRect;
            j.ocrRect = null;
            if (due(j, now, 700)) {
                tapXY(r.centerX(), r.centerY());
                j.note("按识别到的位置点联系人");
                return go(j, S_ENTER, now);
            }
        }

        if (now - j.stepStart > 13000) {
            complete(j, NO_MATCH, "在微信里搜不到「" + j.contact + "」。微信是按备注/昵称搜的，"
                    + "差一个字、或者对方改过备注，就搜不出来。请向用户确认他在微信里看到的名字"
                    + "（完整备注，可能带表情或后缀），确认后把 contact 换成那个名字再调用一次；"
                    + "如果用户说名字没错，就让他先手动在微信里打开那个会话。"
                    + "这一屏看到的字：" + screenSample(root));
        }
        return false;
    }

    // ---------- 4 进会话（详细资料页要再点「发消息」） ----------

    private boolean stepEnter(Job j, AccessibilityNodeInfo root, int W, int H, long now) {
        AccessibilityNodeInfo ed = findEditable(root);
        boolean inChat = ed != null && bounds(ed).top > H * 0.45f;
        if (inChat) {
            String title = chatTitle(root, W, H);
            if (!TextUtils.isEmpty(title) && !compatible(title, j.contact)) {
                complete(j, WRONG_CHAT, "打开的会话是「" + title + "」，不是「" + j.contact
                        + "」，为了不发错人，已经停手。请让用户确认微信里那个人的准确备注，"
                        + "再用正确的名字说一次。");
                return false;
            }
            j.note("已进入会话「" + (TextUtils.isEmpty(title) ? j.contact : title) + "」");
            return go(j, S_INPUT, now);
        }

        // 微信搜到人点进去，先落到「详细资料」页：这一步要点「发消息」
        AccessibilityNodeInfo msgBtn = findByText(root, new String[]{"发消息"}, H * 0.10f);
        if (msgBtn != null) {
            if (due(j, now, 700)) {
                tapNode(msgBtn, j.tries % 3 == 2);
                j.note("详细资料页点「发消息」");
            }
            if (now - j.stepStart > 10000) {
                complete(j, BLOCKED, "打开了「" + j.contact + "」的详细资料页，但「发消息」点不动。"
                        + "请让用户看一眼手机，手动点一下「发消息」再试。");
            }
            return false;
        }

        // 不是好友：微信只给「添加到通讯录」
        if (now - j.stepStart > 1200
                && findByText(root, new String[]{"添加到通讯录"}, H * 0.10f) != null) {
            complete(j, NOT_FRIEND, "「" + j.contact + "」在微信里还不是好友（页面上只有「添加到通讯录」），"
                    + "所以发不了消息。请告诉用户先加好友。");
            return false;
        }

        // 还停在搜索结果页：再点一次结果
        if (topEditable(root, H) != null) {
            AccessibilityNodeInfo hit = pickContact(root, j.contact, H);
            if (hit != null && due(j, now, 900)) {
                tapNode(hit, j.tries % 3 == 2);
                j.note("再点一次搜索结果");
            }
            if (now - j.stepStart > 14000) {
                complete(j, NO_MATCH, "点了「" + j.contact + "」但没进到会话。"
                        + "这一屏看到的字：" + screenSample(root));
            }
            return false;
        }

        // 其它情况：可能是会话页但输入框被收起了，点底部输入区把它叫出来
        if (due(j, now, 1200)) {
            tapXY(W / 2, (int) (H * 0.94f));
            j.note("点底部输入区唤出键盘");
        }
        if (now - j.stepStart > 11000) {
            complete(j, BLOCKED, "没进到和「" + j.contact + "」的聊天界面。"
                    + "这一屏看到的字：" + screenSample(root)
                    + "。可以让用户先手动打开这个人的会话，再让小智发。");
        }
        return false;
    }

    // ---------- 5 输入内容 ----------

    private boolean stepInput(Job j, AccessibilityNodeInfo root, int W, int H, long now) {
        AccessibilityNodeInfo ed = bottomEditable(root, H);
        if (ed == null) {
            // 已经在会话页了，任何输入框都先当目标（有的机型输入框位置和常规不一样）
            AccessibilityNodeInfo any = findEditable(root);
            if (any != null && bounds(any).width() > 0) {
                j.note("用会话里的输入框");
                ed = any;
            }
        }
        if (ed == null) {
            if (due(j, now, 1200)) {
                tapXY(W / 2, (int) (H * 0.94f));
                j.note("点输入框唤出键盘：" + editHint(root));
            }
            if (now - j.stepStart > 6000) {
                complete(j, BLOCKED, "聊天界面里找不到输入框（可能被语音模式或别的窗口挡住）。"
                        + "请让用户看一眼手机，手动点一下输入框。" + tail(j));
            }
            return false;
        }
        if (!j.msgTyped) {
            j.msgTyped = true;
            if (setText(ed, j.msg, true)) j.note("已输入内容");
            return false;
        }
        String cur = text(ed);
        if (cur.contains(j.msg) || cur.replace(" ", "").contains(j.msg.replace(" ", ""))) {
            return go(j, S_SEND, now);
        }
        // 输入没成功，重试一次
        if (now - j.stepStart > 1500) {
            j.msgTyped = false;
            setText(ed, j.msg, false);
        }
        if (now - j.stepStart > 8000) {
            complete(j, BLOCKED, "消息没能输入到和「" + j.contact + "」的会话里。"
                    + "请让用户看一眼手机，手动点一下输入框再试。");
        }
        return false;
    }

    // ---------- 6 点发送 ----------

    private boolean stepSend(Job j, AccessibilityNodeInfo root, int W, int H, long now) {
        if (!due(j, now, 900)) return false;
        AccessibilityNodeInfo send = sendButton(root);
        if (send != null) {
            tapNode(send, j.tries % 3 == 2);
            j.note("点发送");
            j.sentAt = now;
            return go(j, S_CONFIRM, now);
        }
        AccessibilityNodeInfo ed = bottomEditable(root, H);
        if (ed != null && j.tries == 0) {
            // 有些版本「发送」只是文字节点，节点树里捞不到，就点输入框右边那个位置
            Rect r = bounds(ed);
            tapXY(Math.min(W - dp(30), r.right + dp(30)), r.centerY());
            j.tries = 1;
            j.note("按坐标点发送");
            j.sentAt = now;
            return go(j, S_CONFIRM, now);
        }
        j.note("没找到发送按钮");
        if (now - j.stepStart > 3000) {
            complete(j, BLOCKED, "消息已经输入到和「" + j.contact + "」的会话里，但没找到「发送」按钮。"
                    + "请让用户看一眼手机，手动点一下发送。");
        }
        return false;
    }

    // ---------- 7 确认 ----------

    private boolean stepConfirm(Job j, AccessibilityNodeInfo root, long now) {
        if (visibleText(root, j.msg)) {
            complete(j, OK, "已在这台手机上给「" + j.contact + "」发送微信消息：「" + j.msg + "」。"
                    + "微信会话里已经出现这条消息，发送成功。");
            return false;
        }
        AccessibilityNodeInfo ed = findEditable(root);
        boolean empty = ed == null || TextUtils.isEmpty(text(ed));
        if (empty && now - j.sentAt > 700) {
            complete(j, OK, "已在这台手机上给「" + j.contact + "」发送微信消息：「" + j.msg + "」。"
                    + "点完发送后输入框已清空，发送成功。");
            return false;
        }
        // 没发出去：再点一次发送（同一条消息，不会重复发）
        if (!empty && now - j.sentAt > 1800 && now - j.sentAt < 5000) {
            AccessibilityNodeInfo send = sendButton(root);
            if (send != null) {
                tapNode(send, true);
                j.sentAt = now;
                j.note("再点一次发送");
            }
        }
        if (now - j.stepStart > 6000) {
            complete(j, OK_UNSURE, "已经给「" + j.contact + "」点了发送，但没在会话里确认到这条消息。"
                    + "请让用户看一眼微信，确认是否已经发出。");
        }
        return false;
    }

    // ============================ 节点工具 ============================

    private static String pkgOf(AccessibilityNodeInfo root) {
        try {
            CharSequence p = root.getPackageName();
            return p == null ? "" : p.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private static String labelOf(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable e) {
            return TextUtils.isEmpty(pkg) ? "未知界面" : pkg;
        }
    }

    private static String text(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getText();
            return t == null ? "" : t.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private static String desc(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getContentDescription();
            return t == null ? "" : t.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /**
     * 是否"能看见"。
     * 刚被后台拉起来的窗口，isVisibleToUser 有时返回 false（窗口还没拿到焦点），
     * 这时候如果一律跳掉，就会误判成"找不到搜索按钮"。所以拿不到可见标记时，
     * 退一步用「有真实屏幕坐标」来判断。
     */
    private static boolean visible(AccessibilityNodeInfo n) {
        if (n == null) return false;
        try {
            if (n.isVisibleToUser()) return true;
        } catch (Throwable ignored) {}
        Rect r = bounds(n);
        return r.width() > 0 && r.height() > 0 && r.bottom > 0;
    }

    private static Rect bounds(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        try {
            n.getBoundsInScreen(r);
        } catch (Throwable ignored) {}
        return r;
    }

    private static int countNodes(AccessibilityNodeInfo n) {
        int[] c = new int[1];
        countInto(n, c, 0);
        return c[0];
    }

    private static void countInto(AccessibilityNodeInfo n, int[] c, int depth) {
        if (n == null || depth > 30 || c[0] > 200) return;
        c[0]++;
        try {
            for (int i = 0; i < n.getChildCount(); i++) countInto(n.getChild(i), c, depth + 1);
        } catch (Throwable ignored) {}
    }

    /**
     * 微信首页的搜索入口。有的版本是右上角放大镜，有的把搜索框放在顶栏中间，
     * 所以先在上方 25% 的区域里找「搜索」，取最靠右的那个（右上角优先）。
     */
    private static AccessibilityNodeInfo searchEntry(AccessibilityNodeInfo root, int W, int H) {
        AccessibilityNodeInfo best = null;
        int bestX = -1;
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n)) continue;
            String t = text(n), d = desc(n);
            String cls;
            try {
                cls = n.getClassName() == null ? "" : n.getClassName().toString();
            } catch (Throwable e) {
                cls = "";
            }
            boolean hit = t.contains("搜索") || d.contains("搜索") || cls.contains("EditText");
            if (!hit) continue;
            Rect r = bounds(n);
            if (r.width() <= 0 || r.top > H * 0.25f) continue;
            int cx = r.centerX();
            if (cx > bestX) {
                bestX = cx;
                best = n;
            }
        }
        return best;
    }

    /** 顶栏高度（用来在节点找不到时按坐标点右上角） */
    private int topBarY(AccessibilityNodeInfo root, int H) {
        int sb = 0;
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) sb = getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {}
        // 先找顶栏里显示的「微信」「通讯录」这几个字，取最靠下的那个（避开系统标题栏）
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        int best = -1;
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n)) continue;
            String s = text(n).trim();
            if (!"微信".equals(s) && !"通讯录".equals(s) && !"发现".equals(s)) continue;
            Rect r = bounds(n);
            if (r.top > H * 0.22f || r.width() <= 0) continue;
            if (r.centerY() > best) best = r.centerY();
        }
        if (best > 0) return best;
        return sb + dp(28);
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 24) return;
        out.add(n);
        try {
            for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, depth + 1);
        } catch (Throwable ignored) {}
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root) {
        if (root == null) return null;
        try {
            if (root.isEditable()) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo r = findEditable(root.getChild(i));
                if (r != null) return r;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 搜索页的输入框在顶部。 */
    private static AccessibilityNodeInfo topEditable(AccessibilityNodeInfo root, int H) {
        return editableIn(root, H, 0, 0.30f);
    }

    /** 聊天页的输入框在底部。 */
    private static AccessibilityNodeInfo bottomEditable(AccessibilityNodeInfo root, int H) {
        return editableIn(root, H, 0.45f, 1.0f);
    }

    private static AccessibilityNodeInfo editableIn(AccessibilityNodeInfo n, int H, float lo, float hi) {
        if (n == null) return null;
        try {
            if (n.isEditable() && visible(n)) {
                Rect r = bounds(n);
                if (r.top >= H * lo && r.top <= H * hi && r.height() > 0) return n;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo x = editableIn(n.getChild(i), H, lo, hi);
                if (x != null) return x;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean setText(AccessibilityNodeInfo n, String v, boolean focus) {
        if (n == null) return false;
        try {
            if (focus) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, v);
            if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true;
        } catch (Throwable ignored) {}
        // 有的输入框不吃 SET_TEXT，退回到粘贴
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    I.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("xiaozhi", v));
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (n.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /** 搜索结果里的联系人：优先完全同名，其次包含；排除搜索框自己与顶栏。 */
    private static AccessibilityNodeInfo pickContact(AccessibilityNodeInfo root, String contact, int H) {
        List<AccessibilityNodeInfo> hits = null;
        try {
            hits = root.findAccessibilityNodeInfosByText(contact);
        } catch (Throwable ignored) {}
        AccessibilityNodeInfo exact = null, near = null;
        if (hits != null) {
            for (AccessibilityNodeInfo n : hits) {
                if (!visible(n) || insideEditable(n)) continue;
                String s = text(n).trim();
                if (s.isEmpty()) continue;
                Rect r = bounds(n);
                if (r.top < H * 0.10f) continue;   // 顶栏里的字不算
                if (s.equals(contact)) {
                    if (exact == null) exact = n;
                } else if (near == null && s.length() <= contact.length() + 10 && s.contains(contact)) {
                    near = n;
                }
            }
        }
        if (exact != null) return exact;
        if (near != null) return near;
        // findAccessibilityNodeInfosByText 有时对微信无效，自己遍历一遍
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n) || insideEditable(n)) continue;
            String s = text(n).trim();
            if (s.isEmpty() || s.length() > contact.length() + 10) continue;
            Rect r = bounds(n);
            if (r.top < H * 0.10f) continue;
            if (s.equals(contact)) return n;
            if (near == null && s.contains(contact)) near = n;
        }
        return near;
    }

    private static AccessibilityNodeInfo findByText(AccessibilityNodeInfo root, String[] keys, float minTop) {
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n)) continue;
            String s = text(n).trim(), d = desc(n);
            for (String k : keys) {
                if (s.equals(k) || d.equals(k) || s.contains(k)) {
                    Rect r = bounds(n);
                    if (r.top >= minTop) return n;
                }
            }
        }
        return null;
    }

    private static boolean insideEditable(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo t = n;
        for (int i = 0; i < 4 && t != null; i++) {
            try {
                if (t.isEditable()) return true;
                t = t.getParent();
            } catch (Throwable e) {
                return false;
            }
        }
        return false;
    }

    /** 会话页顶部的标题（联系人名/群名）。找不到就返回空串，跳过校验收。 */
    private static String chatTitle(AccessibilityNodeInfo root, int W, int H) {
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        String skip = "微信|通讯录|发现|我|搜索|聊天信息|返回|更多|发送|取消|按住 说话|表情|发消息";
        String best = "";
        int bestW = -1;
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n)) continue;
            String s = text(n).trim();
            if (s.isEmpty() || s.length() > 24) continue;
            if (skip.equals(s) || skip.contains(s)) continue;
            Rect r = bounds(n);
            if (r.top > H * 0.12f || r.width() <= 0) continue;
            if (Math.abs(r.centerX() - W / 2f) > W * 0.34f) continue;
            if (r.width() > bestW) {
                bestW = r.width();
                best = s;
            }
        }
        return best;
    }

    private static String stripGroup(String s) {
        return s.replaceAll("[（(]\\d+[）)]$", "").trim();
    }

    private static boolean compatible(String title, String contact) {
        String a = stripGroup(title), b = stripGroup(contact);
        return a.equals(b) || a.contains(b) || b.contains(a);
    }

    private static AccessibilityNodeInfo sendButton(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        for (AccessibilityNodeInfo n : pool) {
            if (!visible(n)) continue;
            String t = text(n).trim(), d = desc(n).trim();
            if (("发送".equals(t) || "发送".equals(d)) && !isInputPanel(n)) return n;
        }
        return null;
    }

    private static boolean isInputPanel(AccessibilityNodeInfo n) {
        return text(n).contains("说话") || desc(n).contains("说话");
    }

    /** 页面上有没有这段文字（用于确认消息真的出现在会话里）。 */
    private static boolean visibleText(AccessibilityNodeInfo root, String find) {
        try {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(find);
            if (l != null) {
                for (AccessibilityNodeInfo n : l) {
                    if (visible(n) && !insideEditable(n) && text(n).contains(find)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 查不到输入框时，把这一屏所有 EditText 的状态说出来，方便定位。 */
    private static String editHint(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (AccessibilityNodeInfo x : pool) {
            String cls;
            try {
                cls = x.getClassName() == null ? "" : x.getClassName().toString();
            } catch (Throwable e) {
                cls = "";
            }
            if (!cls.contains("EditText")) continue;
            Rect r = bounds(x);
            if (n++ > 0) sb.append("；");
            sb.append("可编辑=").append(x.isEditable())
              .append(" 可见=").append(visible(x))
              .append(" 位置=").append(r.top).append(",").append(r.height());
        }
        return n == 0 ? "屏幕上没有 EditText 控件" : sb.toString();
    }

    /** 失败时给一句"这一屏有什么字"，方便判断卡在哪一页。 */    private static String screenSample(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        collect(root, pool, 0);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (AccessibilityNodeInfo x : pool) {
            if (!visible(x)) continue;
            String s = text(x).trim();
            if (s.isEmpty() || s.length() > 16) continue;
            if (sb.indexOf(s) >= 0) continue;
            if (n++ >= 8) break;
            if (sb.length() > 0) sb.append("、");
            sb.append(s);
        }
        return sb.length() == 0 ? "（没有可读文字）" : sb.toString();
    }

    private int dp(int v) {
        try {
            return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
        } catch (Throwable e) {
            return v * 3;
        }
    }

    // ============================ 点击 ============================

    /** 真手指点击：微信对 ACTION_CLICK 经常不响应，手势最可靠。 */
    private boolean tapXY(int x, int y) {
        try {
            if (x <= 0 || y <= 0) return false;
            Ocr.invalidate();
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 60))
                    .build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 点一个节点：默认手势点它的中心；forceClick 时走 ACTION_CLICK。
     * 两种交替用——手势偶发被系统吞掉，ACTION_CLICK 偶发微信不认，交替最稳。
     */
    private boolean tapNode(AccessibilityNodeInfo n, boolean forceClick) {
        if (n == null) return false;
        Rect r = bounds(n);
        if (!forceClick && r.width() > 0 && r.height() > 0) {
            if (tapXY(r.centerX(), r.centerY())) return true;
        }
        return clickNode(n);
    }

    private static boolean clickNode(AccessibilityNodeInfo n) {
        if (n == null) return false;
        AccessibilityNodeInfo t = n;
        for (int depth = 0; depth < 6 && t != null; depth++) {
            try {
                if (t.isClickable()) {
                    if (t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                t = t.getParent();
            } catch (Throwable e) {
                break;
            }
        }
        try {
            return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 给「精准点击」工具用：按屏幕绝对坐标真手指点一下。 */
    public static boolean tapPoint(int x, int y) {
        Wx svc = I;
        return svc != null && svc.tapXY(x, y);
    }

    /** 给「精准点击」工具用：点一个无障碍节点（手势点中心，ACTION_CLICK 兜底）。 */
    public static boolean tapNodePublic(AccessibilityNodeInfo n) {
        Wx svc = I;
        return svc != null && svc.tapNode(n, false);
    }

    // ============================ 给「关闭应用 / 回桌面」用 ============================

    /** 当前前台是哪个应用（无障碍能看到窗口包名）。 */
    public static String foregroundPkg() {
        if (I == null) return "";
        try {
            AccessibilityNodeInfo root = I.getRootInActiveWindow();
            return pkgOf(root);
        } catch (Throwable e) {
            return "";
        }
    }

    /** 回到桌面。无障碍的 GLOBAL_ACTION_HOME 是最干净的，别的路径由调用方兜底。 */
    public static boolean home() {
        if (I == null) return false;
        try {
            return I.performGlobalAction(GLOBAL_ACTION_HOME);
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean back() {
        if (I == null) return false;
        try {
            return I.performGlobalAction(GLOBAL_ACTION_BACK);
        } catch (Throwable e) {
            return false;
        }
    }

    // ============================ 自检 ============================

    /**
     * 微信链路自检：把"到底哪里不通"一次性说清楚。
     * 用户可以在 设置 → 微信自检 里跑，结果直接显示在屏幕上。
     */
    public static String selfCheck(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("无障碍服务：").append(I == null ? "没连上（这是发不出去的头号原因）"
                : "已连接").append("\n");
        sb.append("系统开关：").append(Perms.a11yOn(c) ? "已打开" : "没打开（去 设置→权限设置→无障碍服务）").append("\n");

        List<Variant> vs = variants(c);
        sb.append("检测到的微信：").append(vs.isEmpty() ? "没有" : String.valueOf(vs.size())).append("\n");
        for (int i = 0; i < vs.size(); i++) {
            sb.append("  ").append(i + 1).append(". ").append(vs.get(i).label)
              .append("（").append(vs.get(i).pkg).append("）\n");
        }

        if (I == null) {
            sb.append("\n结论：无障碍服务没连上，先把 设置 → 权限设置 → 无障碍服务 里"
                    + "「小智控制台·微信自动操作」关掉再打开一次。" );
            return sb.toString();
        }

        String fg = foregroundPkg();
        sb.append("当前前台应用：").append(TextUtils.isEmpty(fg) ? "读不到" : labelOf(c, fg))
          .append("\n");

        AccessibilityNodeInfo root = null;
        try {
            root = I.getRootInActiveWindow();
        } catch (Throwable ignored) {}
        if (root == null) {
            sb.append("读屏幕：拿不到窗口内容（截图/节点都会失败）\n");
        } else {
            sb.append("读屏幕：正常，当前界面有 ").append(countNodes(root)).append(" 个控件\n");
            sb.append("这一屏的文字：").append(screenSample(root)).append("\n");
        }

        sb.append("离屏截图识别：").append(Ocr.available() ? "可用（本地模型）" : "不可用").append("\n");
        sb.append("手势点击：本版本已启用（无障碍配置 canPerformGestures）\n");
        return sb.toString();
    }
}
