package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 抖音直播弹幕（移植自云语/乐听的服务端实现）：
 * 房间解析 → ttwid → push/v2 WebSocket（signature 由 WebView 里的签名引擎生成）
 * → PushFrame/protobuf → gzip → 弹幕队列。
 */
public class Dy {

    static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    static final String UA_M =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";

    private static volatile boolean running = false;
    private static volatile String label = "";
    private static volatile String webRid = "", roomId = "", ttwid = "", title = "", anchor = "", uid = "";
    private static volatile String lastError = "";
    /** 未读弹幕队列：read 一次就取走一条，同一条绝不会念第二遍。 */
    private static final Deque<Msg> LINES = new ArrayDeque<>();
    /** 历史弹幕（含已经念过的）：find 用它往回查，最多留 1000 条并落盘。 */
    private static final Deque<Msg> HISTORY = new ArrayDeque<>();
    private static final int HISTORY_MAX = 1000;
    private static volatile String histRoom = "";
    private static volatile boolean historyLoaded = false;
    private static volatile int sinceSave = 0;
    /** 消息去重：重连后抖音会把刚推过的消息再发一遍，这里挡住。 */
    private static final Set<String> SEEN = new LinkedHashSet<>();
    private static volatile Ws ws;
    private static Thread worker;
    private static volatile Context appCtx;
    /** 连接代际号：每次新建连接 +1，旧心跳发现自己不是当代就自行停止，杜绝循环累积。 */
    private static volatile int connGen = 0;
    private static volatile long lastFrameAt = 0;

    /** 一条弹幕：类型 + 已经过滤好的文字 + 收到的时间。 */
    public static class Msg {
        public final String kind;
        public final String text;
        public final long at;
        Msg(String kind, String text) { this(kind, text, System.currentTimeMillis()); }
        Msg(String kind, String text, long at) { this.kind = kind; this.text = text; this.at = at; }
    }

    public static boolean isRunning() { return running; }
    public static String roomLabel() { return label; }
    public static int pending() { synchronized (LINES) { return LINES.size(); } }

    // ============================ 直播间配置（界面里粘链接） ============================

    private static android.content.SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("mcp", Context.MODE_PRIVATE);
    }

    public static String savedRoom(Context c) {
        return sp(c).getString("dy_room", "");
    }

    public static String savedName(Context c) {
        return sp(c).getString("dy_name", "");
    }

    public static void saveRoom(Context c, String rid, String name) {
        sp(c).edit().putString("dy_room", rid == null ? "" : rid)
                .putString("dy_name", name == null ? "" : name).apply();
    }

    // ==================== 历史弹幕（已念过的也能往回查） ====================

    /** 进程起来后只加载一次；换直播间时会清掉，同一个直播间重连/重启 app 都还在。 */
    private static void loadHistory(Context c) {
        if (historyLoaded || c == null) return;
        historyLoaded = true;
        try {
            String raw = sp(c).getString("dy_history", "");
            histRoom = sp(c).getString("dy_hist_room", "");
            if (raw.isEmpty()) return;
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            synchronized (HISTORY) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String t = o.optString("x", "");
                    if (t.isEmpty()) continue;
                    HISTORY.addLast(new Msg(o.optString("k", "chat"), t, o.optLong("t", 0)));
                }
                while (HISTORY.size() > HISTORY_MAX) HISTORY.removeFirst();
            }
        } catch (Throwable ignored) {}
    }

    /** 每收 20 条落一次盘，停止时也落一次；只存文字，不存原图/个人信息之外的内容。 */
    private static void persistHistory(Context c) {
        if (c == null || !historyLoaded) return;
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            synchronized (HISTORY) {
                for (Msg m : HISTORY) {
                    JSONObject o = new JSONObject();
                    o.put("k", m.kind);
                    o.put("t", m.at);
                    o.put("x", m.text);
                    arr.put(o);
                }
            }
            sp(c).edit().putString("dy_history", arr.toString())
                    .putString("dy_hist_room", histRoom).apply();
        } catch (Throwable ignored) {}
    }

    // ==================== 弹幕读取配置：读什么、怎么读、敏感词 ====================

    /** 可开关的弹幕类型。key 存 SharedPreferences，值是默认开不开。 */
    public static final String[] KINDS = {"chat", "welcome", "gift", "like", "share", "other"};
    public static final String[] KIND_NAMES = {"聊天弹幕", "欢迎进场", "礼物打赏", "点赞", "分享直播间", "其他系统消息"};

    /** 抖音直播常见风险词 → 播报时的安全说法（默认开启，可在设置里关）。 */
    public static final String[][] SAFE_WORDS = {
            {"微信", "某信"}, {"加微信", "加某信"}, {"微信号", "某信号"},
            {"支付宝", "某付宝"}, {"银行卡", "某行卡"}, {"银行卡号", "某行卡号"},
            {"永久", "永某久"}, {"免费领", "免费领（留意风险）"}, {"点击链接", "点某链接"},
            {"私下联系", "私下某系"}, {"加好友", "加某友"}, {"扫码", "扫某码"},
            {"二维码", "某维码"}, {"手机号", "某机号"}, {"电话号码", "某电话号码"},
            {"转账", "转某账"}, {"红包", "红某包"}, {"刷单", "刷某单"}
    };

    /** 每行一条：原词=替换词；# 开头是注释，空行忽略。也接受中文箭头 →。 */
    public static String saveWords(Context c, String text) {
        String s = text == null ? "" : text.trim();
        sp(c).edit().putString("dy_words", s).apply();
        return s;
    }

    public static String savedWords(Context c) {
        return sp(c).getString("dy_words", "");
    }

    /** 用户自定义的词表（换行分隔），解析成 原词→替换词。 */
    private static String[][] customWords(Context c) {
        String raw = savedWords(c);
        if (raw.trim().isEmpty()) return new String[0][];
        List<String[]> out = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] p = s.split("\\s*(?:=|→|->|：|:)\\s*", 2);
            if (p.length == 2 && !p[0].trim().isEmpty() && !p[1].trim().isEmpty())
                out.add(new String[]{p[0].trim(), p[1].trim()});
        }
        return out.toArray(new String[0][]);
    }

    public static boolean kindOn(Context c, String kind) {
        String def = "chat,welcome,gift,like,share,other";
        String on = sp(c).getString("dy_kinds", def);
        if (TextUtils.isEmpty(on)) return true;
        for (String s : on.split(",")) if (s.trim().equals(kind)) return true;
        return false;
    }

    public static void setKind(Context c, String kind, boolean on) {
        Set<String> set = new HashSet<>();
        for (String s : sp(c).getString("dy_kinds", "chat,welcome,gift,like,share,other").split(","))
            if (!s.trim().isEmpty()) set.add(s.trim());
        if (on) set.add(kind); else set.remove(kind);
        StringBuilder sb = new StringBuilder();
        for (String s : KINDS) if (set.contains(s)) {
            if (sb.length() > 0) sb.append(",");
            sb.append(s);
        }
        sp(c).edit().putString("dy_kinds", sb.toString()).apply();
    }

    public static boolean censorOn(Context c) {
        return sp(c).getBoolean("dy_censor", true);
    }

    public static void setCensor(Context c, boolean on) {
        sp(c).edit().putBoolean("dy_censor", on).apply();
    }

    /** 用户写在「我的朗读要求」里的原话，重启后还在。 */
    public static void saveRequest(Context c, String text) {
        sp(c).edit().putString("dy_request", text == null ? "" : text).apply();
    }

    public static String savedRequest(Context c) {
        return sp(c).getString("dy_request", "");
    }

    /**
     * 本地把口语化的要求整理成通顺的提示词（不联网，靠规则清理病句和重复词）。
     * 用户怎么写都行，点「一键生成提示词」后这里输出可以直接给小智读的版本。
     */
    public static String buildLocalPrompt(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String s = raw.trim();
        // 语音输入里的口头禅，先去掉
        for (String f : new String[]{"那个", "就是说", "然后呢", "然后", "嗯", "呃", "啊", "对吧",
                "反正", "其实吧", "这个这个", "怎么说呢", "要注意的时候", "总之", "然后这个"}) {
            s = s.replace(f, " ");
        }
        // 「重 重复」「一 一点」这类语音重复
        s = s.replaceAll("([\\u4e00-\\u9fa5])\\s+\\1", "$1");
        s = s.replaceAll("([\\u4e00-\\u9fa5]{2,})\\s+\\1", "$1");
        // 没意义的尾巴
        s = s.replace("不然就没意思了", "").replace("就那样吧", "").replace("对对对", "");
        // 说法统一
        s = s.replace("念出来", "朗读").replace("读出来", "朗读")
                .replace("念一下", "朗读").replace("读一下", "朗读")
                .replace("念弹幕", "朗读弹幕").replace("读弹幕", "朗读弹幕");

        String[] parts = s.split("[。！？!?；;\\n]+|，(?=[^，]{4,})");
        List<String> lines = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim().replaceAll("^[，,、\\s]+|[，,、\\s]+$", "");
            if (t.length() < 2) continue;
            if (!t.startsWith("请") && !t.startsWith("不要") && !t.startsWith("当")
                    && !t.startsWith("如果") && !t.startsWith("遇到") && !t.startsWith("只")
                    && !t.startsWith("按")) t = "请" + t;
            if (!t.endsWith("。") && !t.endsWith("！")) t += "。";
            lines.add(t);
        }
        if (lines.isEmpty()) return "请按抖音直播规范朗读弹幕，风险词用安全说法替换，同一条不要重复念。";
        StringBuilder sb = new StringBuilder("请按以下要求朗读抖音直播弹幕（只执行，不要解释）：\n");
        for (int i = 0; i < lines.size(); i++) sb.append(i + 1).append(". ").append(lines.get(i)).append("\n");
        sb.append(lines.size() + 1).append(". 遵守抖音直播规范：不直接读出微信号、支付宝账号、手机号和外部平台联系方式，"
                + "风险词用安全说法替换；同一条弹幕不要重复念。");
        return sb.toString().trim();
    }

    /** 一键复制给豆包/DeepSeek 的提示词，让它们按标准格式生成词表。 */
    public static String promptForAi() {
        return "请帮我整理一份「抖音直播弹幕朗读敏感词表」，给手机上的小智朗读弹幕用，要求只输出规则本身。\n"
                + "背景：抖音直播规范要求不直接念出微信号、支付宝、手机号、外部平台联系方式、绝对化用语等风险内容，"
                + "朗读时要替换成安全说法，例如：微信→某信，支付宝→某付宝，永久→永某久。\n"
                + "输出格式（每行一条，不要让解释、不要代码块、不要编号）：\n"
                + "# 这是注释，可写这一行的意思\n"
                + "微信=某信\n"
                + "支付宝=某付宝\n"
                + "永久=永某久\n"
                + "请按上面格式，按抖音直播规范再补充至少 20 条常见风险词的替换规则，"
                + "只输出「原词=替换词」的行，不要输出别的文字。";
    }

    /** 从剪贴板粘进来的 AI 回复里，抠出「原词=替换词」的行；返回整理后的标准文本。 */
    public static String fromAiText(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim().replace("`", "");
            if (s.length() > 2 && s.charAt(0) == '-') s = s.substring(1).trim();
            if (s.isEmpty() || s.startsWith("```") || s.startsWith("#") || s.startsWith("//")) continue;
            String[] p = s.split("\\s*(?:=|→|->|：|:)\\s*", 2);
            if (p.length == 2 && !p[0].trim().isEmpty() && !p[1].trim().isEmpty()) {
                if (out.length() > 0) out.append("\n");
                out.append(p[0].trim()).append("=").append(p[1].trim());
            }
        }
        return out.toString();
    }

    /** 敏感词替换：内置表 + 用户自定义表，都不命中就原样返回。 */
    private static String safe(Context c, String s) {
        if (TextUtils.isEmpty(s)) return s;
        if (!censorOn(c)) return s;
        String out = s;
        for (String[] w : SAFE_WORDS) out = out.replace(w[0], w[1]);
        for (String[] w : customWords(c)) out = out.replace(w[0], w[1]);
        return out;
    }

    private static void remember(String id) {
        if (TextUtils.isEmpty(id)) return;
        synchronized (SEEN) {
            SEEN.add(id);
            while (SEEN.size() > 500) SEEN.remove(SEEN.iterator().next());
        }
    }

    private static boolean isNew(String id) {
        if (TextUtils.isEmpty(id)) return true;
        synchronized (SEEN) { return !SEEN.contains(id); }
    }

    /** 只解析、不连接：返回识别到的直播间号，失败返回 null。 */
    public static String resolveId(String input) {
        return resolve(input);
    }

    /** 解析 + 校验的结果：ok=false 表示这个号进不去，别存。 */
    public static class Room {
        public boolean ok;
        public String rid = "", text = "";
    }

    /** 解析后在后台校验一下这个直播间现在什么情况。 */
    public static Room inspect(String rid) {
        Room r = new Room();
        r.rid = rid;
        String tt = getTtwid(rid);
        if (tt == null || tt.isEmpty()) {
            r.ok = true; // 没网也先存着，等有网再连
            r.text = rid + "（手机没网，没能校验）";
            return r;
        }
        Map<String, String> room = enter(rid, tt);
        if (room == null) {
            r.ok = false;
            r.text = "这个直播间进不去，可能不是直播间链接，换一条分享链接试试";
            return r;
        }
        String st = room.getOrDefault("status", "0");
        String nick = room.getOrDefault("anchor", "");
        String t = room.getOrDefault("title", "");
        StringBuilder sb = new StringBuilder(rid);
        if (!nick.isEmpty()) sb.append(" · ").append(nick);
        sb.append(" · ").append("2".equals(st) ? "正在直播" : "当前未开播");
        if (!t.isEmpty() && "2".equals(st)) sb.append(" · ").append(t);
        r.ok = true;
        r.text = sb.toString();
        return r;
    }

    public static synchronized String control(Context c, JSONObject a) {
        String action = a.optString("action", "status");
        String room = a.optString("room", "").trim();
        if ("start".equals(action)) {
            if (running) return "已经在读「" + label + "」的弹幕了。";
            if (room.isEmpty()) room = savedRoom(c);
            if (room.isEmpty()) return "还没有设置直播间。请打开手机上的「小智MCP控制台」→ 设置 → 直播弹幕，把直播间分享链接粘进去保存；保存后对我说一声，我再重新读取。不用告诉我房间号。";
            try {
                return start(c, room);
            } catch (Exception e) {
                running = false;
                return "开始读取弹幕失败：" + msg(e);
            }
        }
        if ("read".equals(action)) {
            if (!running) return "现在没有在读弹幕。先用 danmu_control 的 start 打开某个直播间。";
            int n = Tools.clamp(a.optInt("count", 5), 1, 20);
            int wait = Tools.clamp(a.optInt("wait", 3), 0, 20);
            long end = System.currentTimeMillis() + wait * 1000L;
            // 等到真的有新弹幕再返回；取走后队列里就没有它了，下一次绝不会重复念。
            while (pending() == 0 && System.currentTimeMillis() < end) {
                try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            }
            return drain(n);
        }
        if ("find".equals(action) || "search".equals(action) || "query".equals(action)
                || "history".equals(action)) {
            // 往回查：已念过的、没勾选类型的都不算，只查真正收到过的历史。
            loadHistory(c);
            String q = a.optString("q", a.optString("query", ""));
            int n = Tools.clamp(a.optInt("count", 5), 1, 10);
            int minutes = Tools.clamp(a.optInt("minutes", 0), 0, 1440);
            return find(c, q, n, minutes);
        }
        if ("stop".equals(action)) {
            stop();
            persistHistory(appCtx != null ? appCtx : c);
            return "已停止读取弹幕。";
        }
        return "弹幕监听：" + (running ? "正在读「" + label + "」，待读 " + pending() + " 条，历史 "
                + historySize() + " 条" : "未开启") + (lastError.isEmpty() ? "" : "（上次错误：" + lastError + "）")
                + (historySize() > 0 ? "；可以让我查刚才的弹幕。" : "");
    }

    /** 取走 n 条未读弹幕：取走即消费，重复调用不会念到同一条。 */
    private static String drain(int n) {
        List<Msg> got = new ArrayList<>();
        synchronized (LINES) {
            for (int i = 0; i < n && !LINES.isEmpty(); i++) got.add(LINES.removeFirst());
        }
        if (got.isEmpty()) return "直播间「" + label + "」暂时没有新弹幕，稍后再读。";
        StringBuilder sb = new StringBuilder("直播间「").append(label).append("」的新弹幕：\n");
        for (Msg m : got) sb.append(m.text).append("\n");
        return sb.toString().trim();
    }

    /** 历史里有多少条（状态提示用）。 */
    public static int historySize() { synchronized (HISTORY) { return HISTORY.size(); } }

    /**
     * 往回查：q 可以是记得的原话，也可以是「有没有人说要买什么东西」这种意思。
     * 不要求一字不差，按字/词/数字相似度打分，返回最像的几条，让小智念给用户确认。
     */
    private static String find(Context c, String q, int n, int minutes) {
        String title = label.isEmpty() ? savedName(c) : label;
        if (title.isEmpty()) title = "直播间";
        List<Msg> all;
        synchronized (HISTORY) { all = new ArrayList<>(HISTORY); }
        if (minutes > 0) {
            long from = System.currentTimeMillis() - minutes * 60000L;
            List<Msg> recent = new ArrayList<>();
            for (Msg m : all) if (m.at >= from) recent.add(m);
            all = recent;
        }
        if (all.isEmpty()) {
            return "最近" + (minutes > 0 ? minutes + " 分钟内" : "") + "还没有可查的历史弹幕。"
                    + (running ? "" : " 先 start 听一会儿，我再帮你找。");
        }
        String nq = norm(q);
        List<Scored> hits = new ArrayList<>();
        if (!nq.isEmpty()) {
            for (Msg m : all) {
                double s = similarity(nq, norm(m.text));
                if (s >= 0.08) hits.add(new Scored(m, s));
            }
            Collections.sort(hits, (x, y) -> Double.compare(y.score, x.score));
        }
        // 像的排前面；不够就拿最近的补上，保证总有几条能念给用户确认。
        List<Scored> out = new ArrayList<>();
        Set<String> picked = new HashSet<>();
        for (Scored h : hits) {
            if (out.size() >= n) break;
            if (picked.add(key(h.msg))) out.add(h);
        }
        for (int i = all.size() - 1; i >= 0 && out.size() < n; i--) {
            Msg m = all.get(i);
            if (picked.add(key(m))) out.add(new Scored(m, 0));
        }
        SimpleDateFormat df = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        StringBuilder sb = new StringBuilder();
        sb.append(nq.isEmpty()
                ? "「" + title + "」最近 " + all.size() + " 条历史弹幕（已念过的也能查）："
                : "在「" + title + "」最近 " + all.size() + " 条历史弹幕里，和「" + q + "」比较像的：");
        for (int i = 0; i < out.size(); i++) {
            Scored h = out.get(i);
            sb.append("\n").append(i + 1).append(". ").append(confidence(h.score)).append(" ")
                    .append(df.format(new Date(h.msg.at == 0 ? System.currentTimeMillis() : h.msg.at)))
                    .append(" ").append(h.msg.text);
        }
        sb.append("\n请把这几条念给用户听，问他是不是其中一条；只是相似，不要当成确定答案。");
        return sb.toString().trim();
    }

    private static String key(Msg m) { return m.at + "|" + m.text; }

    static class Scored {
        final Msg msg;
        final double score;
        Scored(Msg m, double s) { msg = m; score = s; }
    }

    private static String confidence(double s) {
        if (s >= 0.55) return "〔很可能就是这条〕";
        if (s >= 0.25) return "〔有点像〕";
        if (s >= 0.08) return "〔可能相关〕";
        return "〔最近的一条〕";
    }

    /** 只留字母和数字，去掉标点空白，让「要买什么？」和「要买什么」能比对。 */
    private static String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.CHINA).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static Set<String> grams(String s) {
        Set<String> g = new HashSet<>();
        if (s.length() == 1) g.add(s);
        for (int i = 0; i + 1 < s.length(); i++) g.add(s.substring(i, i + 2));
        return g;
    }

    private static final String[] STOP_WORDS = {
            "有没有", "是不是", "刚才", "之前", "以前", "那条", "一条", "这条",
            "有人", "用户", "说要", "什么", "怎么", "这个", "那个", "帮我",
            "请问", "一下", "告诉", "大概", "好像", "记得", "听到", "听岔",
            "没听清", "再看看", "看看", "弹幕", "直播间", "帮找", "查一下"
    };

    /** 四个信号：单字重合、两字片段、关键词、数字。 */
    private static double similarity(String q, String text) {
        if (q.isEmpty() || text.isEmpty()) return 0;
        if (q.length() >= 2 && text.contains(q)) return 0.98;
        if (text.length() >= 2 && q.contains(text)) return 0.86;
        Set<String> qc = new HashSet<>();
        for (int i = 0; i < q.length(); i++) qc.add(String.valueOf(q.charAt(i)));
        int charHit = 0;
        for (String ch : qc) if (text.contains(ch)) charHit++;
        double charScore = (double) charHit / qc.size();

        Set<String> qg = grams(q);
        int gramHit = 0;
        for (String g : qg) if (text.contains(g)) gramHit++;
        double gramScore = qg.isEmpty() ? 0 : (double) gramHit / qg.size();

        String kw = q;
        for (String w : STOP_WORDS) kw = kw.replace(w, " ");
        Matcher km = Pattern.compile("[\\p{L}\\p{N}]+").matcher(kw);
        double total = 0, hit = 0;
        while (km.find()) {
            String t = km.group();
            double w = t.length() == 1 ? 0.6 : 1.0;
            total += w;
            if (text.contains(t)) hit += w;
        }
        double kwScore = total == 0 ? 0 : hit / total;

        return 0.3 * charScore + 0.3 * gramScore + 0.25 * kwScore + 0.15 * digitScore(q, text);
    }

    private static double digitScore(String q, String text) {
        Set<String> a = digits(q), b = digits(text);
        if (a.isEmpty()) return 0;
        int hit = 0;
        for (String d : a) if (b.contains(d)) hit++;
        return (double) hit / a.size();
    }

    private static Set<String> digits(String s) {
        Set<String> out = new HashSet<>();
        Matcher m = Pattern.compile("\\d{2,}").matcher(s);
        while (m.find()) out.add(m.group());
        return out;
    }

    private static String start(Context c, String input) throws Exception {
        String rid = resolve(input);
        if (rid == null) return "没认出直播间号：「" + input + "」";
        webRid = rid;
        ttwid = getTtwid(rid);
        if (ttwid == null || ttwid.isEmpty()) return "没能拿到抖音访客凭证，请检查手机网络。";
        Map<String, String> room = enter(rid);
        if (room == null) return "抖音没返回直播间「" + rid + "」的信息，可能未开播或号码有误。";
        roomId = room.get("roomId");
        title = room.getOrDefault("title", "");
        anchor = room.getOrDefault("anchor", "");
        String status = room.getOrDefault("status", "0");
        if (!"2".equals(status)) {
            String sig = Signer.sign(c, "0123456789abcdef0123456789abcdef");
            String engine = sig.isEmpty() ? "签名引擎没加载（弹幕会失败）" : "签名引擎正常";
            return "直播间「" + rid + "」现在没在直播（状态 " + status + "），" + engine + "。";
        }
        label = anchor.isEmpty() ? rid : (anchor + " 的直播间");
        appCtx = c.getApplicationContext();
        loadHistory(appCtx);
        if (!rid.equals(histRoom)) {
            // 换直播间才清历史；同一个房间重连、重启 app 都保留最近 1000 条供回查。
            synchronized (HISTORY) { HISTORY.clear(); }
            synchronized (SEEN) { SEEN.clear(); }
            histRoom = rid;
            persistHistory(appCtx);
        }
        LINES.clear();
        lastError = "";
        connGen++;                 // 让上一次读取可能残留的心跳循环失效
        running = true;
        lastFrameAt = System.currentTimeMillis();
        connect(c);
        String t = title.isEmpty() ? "" : "，主题：" + title;
        return "开始读取「" + label + "」的弹幕" + t + "。可以让我念最新的弹幕，"
                + "没听清也可以让我用 find 往回查最近 1000 条。";
    }

    private static void stop() {
        running = false;
        connGen++;                 // 让当前心跳循环失效
        Ws w = ws;
        ws = null;
        if (w != null) {
            try { w.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 网络恢复 / WiFi↔流量切换时由 Ctl 调用：立刻打断当前连接进入重连，
     * 不必等固定 4 秒退避。旧 socket 在切换后多为半开，等心跳发现要几十秒。
     */
    public static void kick() {
        if (!running) return;
        connGen++;                 // 旧心跳立即失效，新连接会开启新心跳
        Ws w = ws;
        if (w != null) {
            try { w.close(); } catch (Throwable ignored) {}
        }
        lastError = "网络变化，正在重连";
    }

    // ============================ 房间解析 ============================

    private static String resolve(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty()) return null;

        // 1) 就是纯直播间号
        if (s.matches("\\d{4,20}")) return normalize(s);

        // 2) 分享文案里的链接（抖音短链、直播间链接都算）
        Matcher um = Pattern.compile("https?://[^\\s\"'<>，,。、；;）)】\\]]+").matcher(s);
        while (um.find()) {
            String r = fromUrl(um.group());
            if (r != null) return r;
        }

        // 3) 「直播间号：123456」这类文案
        Matcher rm = Pattern.compile("(?:直播间号|直播间id|房间号|room_?id|web_?rid)\\s*[:：=]?\\s*(\\d{4,20})",
                Pattern.CASE_INSENSITIVE).matcher(s);
        if (rm.find()) return normalize(rm.group(1));

        // 4) 文案里的 16~20 位长数字（抖音内部房间 id）
        Matcher lm = Pattern.compile("(?<!\\d)(\\d{16,20})(?!\\d)").matcher(s);
        if (lm.find()) return normalize(lm.group(1));

        // 5) 文案里的 6~15 位数字（web 直播间号）
        Matcher sm = Pattern.compile("(?<!\\d)(\\d{6,15})(?!\\d)").matcher(s);
        if (sm.find()) return sm.group(1);

        // 6) 兜底：把所有数字抠出来
        String raw = s.replaceAll("[^0-9]", "");
        return raw.isEmpty() ? null : normalize(raw);
    }

    /** 从链接里认直播间号：live.douyin.com/xxx、reflow/长id、v.douyin.com 短链都支持。 */
    private static String fromUrl(String url) {
        String r = idInUrl(url);
        if (r != null) return r;
        String u = url;
        for (int i = 0; i < 4; i++) {
            String loc = location(u);
            if (loc == null || loc.isEmpty()) break;
            if (loc.startsWith("/")) loc = "https://" + hostOf(u) + loc;
            String r2 = idInUrl(loc);
            if (r2 != null) return r2;
            u = loc;
        }
        // 短链返回 200 页面里再用 JS 跳转的情况
        String body = http(url, null, UA_M);
        if (body != null) {
            Matcher m = Pattern.compile("(?:reflow/|live\\.douyin\\.com/)(\\d{6,20})").matcher(body);
            if (m.find()) return normalize(m.group(1));
        }
        return null;
    }

    private static String idInUrl(String url) {
        Matcher m = Pattern.compile("live\\.douyin\\.com/(?:webcast/)?(\\d{4,20})").matcher(url);
        if (m.find()) return m.group(1);
        m = Pattern.compile("reflow/(\\d{4,20})").matcher(url);
        if (m.find()) return normalize(m.group(1));
        m = Pattern.compile("[?&](?:room_id|web_rid|roomId|roomid)=(\\d{4,20})").matcher(url);
        if (m.find()) return normalize(m.group(1));
        m = Pattern.compile("(?<!\\d)(\\d{16,20})(?!\\d)").matcher(url);
        if (m.find()) return normalize(m.group(1));
        return null;
    }

    private static String hostOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "v.douyin.com" : h;
        } catch (Exception e) {
            return "v.douyin.com";
        }
    }

    private static String location(String url) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setInstanceFollowRedirects(false);
            con.setConnectTimeout(8000);
            con.setReadTimeout(8000);
            con.setRequestProperty("User-Agent", UA_M);
            con.setRequestProperty("Accept", "text/html,application/xhtml+xml");
            con.getResponseCode();
            String loc = con.getHeaderField("Location");
            return loc == null ? "" : loc;
        } catch (Exception e) {
            return null;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    /** 19 位长号换 web 端的短号，其余原样返回。 */
    private static String normalize(String id) {
        if (id == null) return null;
        String raw = id.replaceAll("[^0-9]", "");
        if (raw.isEmpty()) return null;
        if (raw.length() <= 15) return raw;
        // 19 位长号 → reflow 页面换短号
        String html = http("https://webcast.amemv.com/douyin/webcast/reflow/" + raw, null, UA_M);
        if (html == null) return raw;
        String t = html.replaceAll("\\\\+\"", "\"");
        Matcher m = Pattern.compile("\"webRid\"\\s*:\\s*\"([0-9]{4,20})\"").matcher(t);
        if (m.find()) return m.group(1);
        m = Pattern.compile("\"web_rid\"\\s*:\\s*\"([0-9]{4,20})\"").matcher(t);
        if (m.find()) return m.group(1);
        return raw;
    }

    private static String getTtwid(String rid) {
        Map<String, String> h = new HashMap<>();
        h.put("Accept", "text/html,application/xhtml+xml");
        Resp r = req("https://live.douyin.com/" + rid, h, UA, false);
        String t = findTtwid(r.cookies);
        if (t == null && !r.location.isEmpty()) {
            String loc = r.location.startsWith("http") ? r.location : "https://live.douyin.com" + r.location;
            Resp r2 = req(loc, h, UA, true);
            t = findTtwid(r2.cookies);
        }
        if (t == null) {
            Resp r3 = req("https://live.douyin.com/", h, UA, true);
            t = findTtwid(r3.cookies);
        }
        return t;
    }

    private static String findTtwid(String cookies) {
        if (cookies == null) return null;
        Matcher m = Pattern.compile("ttwid=([^;\\s]+)").matcher(cookies);
        return m.find() ? m.group(1) : null;
    }

    private static Map<String, String> enter(String rid) {
        return enter(rid, ttwid);
    }

    private static Map<String, String> enter(String rid, String tt) {
        String qs = "aid=6383&app_name=douyin_web&live_id=1&device_platform=web&language=zh-CN"
                + "&enter_from=web_live&cookie_enabled=true&screen_width=1920&screen_height=1080"
                + "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome&browser_version=120.0.0.0"
                + "&web_rid=" + URLEncoder.encode(rid);
        Map<String, String> h = new HashMap<>();
        h.put("Cookie", "ttwid=" + tt);
        h.put("Referer", "https://live.douyin.com/");
        h.put("Accept", "application/json, text/plain, */*");
        String body = http("https://live.douyin.com/webcast/room/web/enter/?" + qs, h, UA);
        if (body == null || body.trim().isEmpty()) return null;
        try {
            JSONObject j = new JSONObject(body);
            JSONObject d = j.optJSONObject("data");
            org.json.JSONArray arr = d == null ? null : d.optJSONArray("data");
            JSONObject room = arr == null || arr.length() == 0 ? null : arr.optJSONObject(0);
            if (room == null) return null;
            Map<String, String> out = new HashMap<>();
            out.put("roomId", room.optString("id_str", ""));
            out.put("status", room.optString("status", "0"));
            out.put("title", room.optString("title", ""));
            String nick = room.optString("nickname", "");
            JSONObject owner = room.optJSONObject("owner");
            if (nick.isEmpty() && owner != null) nick = owner.optString("nickname", "");
            out.put("anchor", nick);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ============================ 弹幕连接 ============================

    private static void connect(final Context ctx) {
        final String rid = roomId;
        worker = new Thread(() -> {
            while (running) {
                try {
                    long now = System.currentTimeMillis();
                    String did = "73" + String.format(Locale.CHINA, "%015d", (long) (Math.random() * 1e15));
                    uid = did;
                    String cursor = "d-1_u-1_fh-7392091211001140287_t-" + now + "_r-1";
                    String internal = "internal_src:dim|wss_push_room_id:" + rid
                            + "|wss_push_did:" + did + "|first_req_ms:" + (now - 120)
                            + "|fetch_time:" + now + "|seq:1|wss_info:0-" + now
                            + "-0-0|wrds_v:7392094459690748497";

                    LinkedHashMap<String, String> p = new LinkedHashMap<>();
                    p.put("app_name", "douyin_web");
                    p.put("version_code", "180800");
                    p.put("webcast_sdk_version", "1.0.14-beta.0");
                    p.put("update_version_code", "1.0.14-beta.0");
                    p.put("compress", "gzip");
                    p.put("device_platform", "web");
                    p.put("cookie_enabled", "true");
                    p.put("screen_width", "1536");
                    p.put("screen_height", "864");
                    p.put("browser_language", "zh-CN");
                    p.put("browser_platform", "Win32");
                    p.put("browser_name", "Mozilla");
                    p.put("browser_version", UA);
                    p.put("browser_online", "true");
                    p.put("tz_name", "Asia/Shanghai");
                    p.put("cursor", cursor);
                    p.put("internal_ext", internal);
                    p.put("host", "https://live.douyin.com");
                    p.put("aid", "6383");
                    p.put("live_id", "1");
                    p.put("did_rule", "3");
                    p.put("endpoint", "live_pc");
                    p.put("support_wrds", "1");
                    p.put("user_unique_id", did);
                    p.put("im_path", "/webcast/im/fetch/");
                    p.put("identity", "audience");
                    p.put("need_persist_msg_count", "15");
                    p.put("insert_task_id", "");
                    p.put("live_reason", "");
                    p.put("room_id", rid);
                    p.put("heartbeatDuration", "0");
                    p.put("sub_room_id", rid);
                    p.put("sub_channel_id", "");
                    p.put("device_type", "");
                    p.put("ac", "");

                    StringBuilder sb = new StringBuilder();
                    for (Map.Entry<String, String> e : p.entrySet()) {
                        if (sb.length() > 0) sb.append("&");
                        sb.append(e.getKey()).append("=").append(URLEncoder.encode(e.getValue(), "UTF-8"));
                    }
                    String base = sb.toString();

                    String signSource = "";
                    for (String k : new String[]{"live_id", "aid", "version_code", "webcast_sdk_version", "room_id",
                            "sub_room_id", "sub_channel_id", "did_rule", "user_unique_id",
                            "device_platform", "device_type", "ac", "identity"}) {
                        String v = p.get(k);
                        signSource += k + "=" + (v == null ? "" : v) + ",";
                    }
                    signSource = signSource.substring(0, signSource.length() - 1);
                    String md5 = md5hex(signSource);
                    String signature = Signer.sign(ctx, md5);
                    if (signature == null || signature.isEmpty()) {
                        lastError = "签名引擎没生成 signature";
                        Thread.sleep(5000);
                        continue;
                    }
                    String url = "wss://webcast100-ws-web-lq.douyin.com/webcast/im/push/v2/?" + base
                            + "&signature=" + URLEncoder.encode(signature, "UTF-8");

                    Map<String, String> h = new HashMap<>();
                    h.put("Cookie", "ttwid=" + ttwid);
                    h.put("Origin", "https://live.douyin.com");
                    h.put("User-Agent", UA);
                    h.put("Accept-Language", "zh-CN,zh;q=0.9");

                    final byte[] hb = new byte[]{0x3a, 0x02, 'h', 'b'};
                    final int myGen = ++connGen;
                    final Ws[] selfRef = new Ws[1];   // 匿名类里要引用「本连接」，用容器持有
                    Ws myWs = new Ws(url, h, new Ws.L() {
                        @Override public void onOpen() {
                            lastError = "";
                            lastFrameAt = System.currentTimeMillis();
                            final Handler hh = new Handler(Looper.getMainLooper());
                            final Runnable beat = new Runnable() {
                                @Override public void run() {
                                    // 只有「还在读 + 是当代连接 + socket 还开着」才继续。
                                    // 任何一条不满足就退出且不再续命——这是防止旧心跳反复堆积的关键。
                                    Ws cur = ws;
                                    if (!running || myGen != connGen || cur != selfRef[0]
                                            || cur == null || !cur.isOpen()) return;
                                    // 假死兜底：60 秒一个业务帧都没收到，主动断开触发重连，
                                    // 避免半开连接挂着但从来不吐弹幕（后台最容易被误判为「在读」）。
                                    if (System.currentTimeMillis() - lastFrameAt > 60000) {
                                        lastError = "连接假死，自动重连";
                                        try { cur.close(); } catch (Throwable ignored) {}
                                        return;
                                    }
                                    try { cur.sendPing(hb); } catch (Throwable ignored) {}
                                    hh.postDelayed(this, 5000);
                                }
                            };
                            hh.postDelayed(beat, 5000);
                        }

                        @Override public void onText(String s) {}

                        @Override public void onBinary(byte[] b) {
                            lastFrameAt = System.currentTimeMillis();
                            onFrame(b);
                        }

                        @Override public void onClose(String why) {
                            lastError = why;
                        }
                    });
                    selfRef[0] = myWs;
                    ws = myWs;
                    myWs.connect();
                } catch (Throwable e) {
                    lastError = msg(e);
                }
                if (running) {
                    // 3 秒基础退避 + 0~1.5 秒抖动：网络恢复时尽快重连，
                    // 又不会多条连接同时齐刷刷冲击抖音被限流。
                    long wait = 3000 + (long) (Math.random() * 1500);
                    try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
                }
            }
        }, "douyin-danmu");
        worker.setDaemon(true);
        worker.start();
    }

    private static void onFrame(byte[] frame) {
        try {
            List<Field> pf = fields(frame);
            String type = str(pf, 7);
            byte[] payload = bytes(pf, 8);
            if (payload == null || "hb".equals(type)) return;
            byte[] rsp;
            try {
                rsp = gunzip(payload);
            } catch (Exception e) {
                rsp = payload;
            }
            List<Field> rf = fields(rsp);
            boolean needAck = num(rf, 9) != 0;
            String internalExt = str(rf, 5);
            if (needAck && !internalExt.isEmpty() && ws != null) ws.sendBinary(ack(internalExt));

            for (Field f : rf) {
                if (f.no != 1 || f.wire != 2 || f.buf == null) continue;
                List<Field> m = fields(f.buf);
                String method = str(m, 1);
                byte[] mp = bytes(m, 2);
                if (mp == null) continue;
                // 用消息体做指纹：重连后同一条消息会被再推一次，靠它挡住重复朗读
                String id = mid(method, mp);
                if ("WebcastChatMessage".equals(method)) {
                    List<Field> cf = fields(mp);
                    String content = str(cf, 3);
                    if (content.isEmpty()) continue;
                    push(id, "chat", nickOf(cf, 2), content);
                } else if ("WebcastMemberMessage".equals(method)) {
                    String n2 = nickOf(fields(mp), 2);
                    if (!n2.isEmpty()) push(id, "welcome", "", "〔欢迎 " + n2 + " 进入直播间〕");
                } else if ("WebcastGiftMessage".equals(method)) {
                    List<Field> gf = fields(mp);
                    String gift = "";
                    byte[] gb = bytes(gf, 15);
                    if (gb != null) {
                        List<Field> g = fields(gb);
                        gift = str(g, 16);
                        if (gift.isEmpty()) gift = str(g, 2);
                    }
                    int rep = (int) num(gf, 5);
                    if (rep <= 0) rep = 1;
                    if (!gift.isEmpty()) push(id, "gift", "", "〔" + nickOf(gf, 7) + " 送出 " + gift
                            + (rep > 1 ? " ×" + rep : "") + "〕");
                } else if ("WebcastLikeMessage".equals(method)) {
                    push(id, "like", "", "〔" + nickOf(fields(mp), 2, 7) + " 点了赞〕");
                } else if ("WebcastShareMessage".equals(method)) {
                    push(id, "share", "", "〔" + nickOf(fields(mp), 2, 7) + " 分享了直播间〕");
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 昵称：从 User 子消息的第 3 段取，取不到就留空，不硬凑「观众」占字数。 */
    private static String nickOf(List<Field> mf, int... indexes) {
        for (int i : indexes) {
            byte[] ub = bytes(mf, i);
            if (ub == null) continue;
            String n = str(fields(ub), 3).trim();
            if (!n.isEmpty()) return n;
        }
        return "";
    }

    /** 消息指纹：method + 消息体前 80 字节做 MD5，重连重推也能认出来。 */
    private static String mid(String method, byte[] mp) {
        try {
            StringBuilder sb = new StringBuilder(method).append("|");
            int n = Math.min(mp.length, 80);
            for (int i = 0; i < n; i++) sb.append((char) (mp[i] & 0xFF));
            return md5hex(sb.toString()).substring(0, 16);
        } catch (Exception e) {
            return "";
        }
    }

    private static void push(String id, String kind, String nick, String content) {
        if (TextUtils.isEmpty(content)) return;
        Context c = appCtx;
        if (c != null && !kindOn(c, kind)) return;   // 这一类没勾选，直接丢掉
        if (!isNew(id)) return;                     // 已经念过（或重连重推），丢掉
        remember(id);
        String line = TextUtils.isEmpty(nick) ? content : nick + "：" + content;
        if (c != null) line = safe(c, line);        // 敏感词替换
        Msg m = new Msg(kind, line);
        synchronized (LINES) {
            LINES.addLast(m);
            while (LINES.size() > 200) LINES.removeFirst();
        }
        // 念过的也留一份历史，find 才能往回查；最多 1000 条，定期落盘。
        synchronized (HISTORY) {
            HISTORY.addLast(m);
            while (HISTORY.size() > HISTORY_MAX) HISTORY.removeFirst();
        }
        if (++sinceSave >= 20) {
            sinceSave = 0;
            persistHistory(c);
        }
    }

    private static byte[] ack(String internalExt) {
        byte[] pe = internalExt.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] ack = "ack".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        bo.write(0x3a);
        writeVarint(bo, ack.length);
        bo.write(ack, 0, ack.length);
        bo.write(0x42);
        writeVarint(bo, pe.length);
        bo.write(pe, 0, pe.length);
        return bo.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream bo, long n) {
        while (n > 0x7F) {
            bo.write((int) ((n & 0x7F) | 0x80));
            n >>>= 7;
        }
        bo.write((int) n);
    }

    // ============================ protobuf 最小解析 ============================

    static class Field {
        int no, wire;
        long v;
        byte[] buf;
    }

    static List<Field> fields(byte[] b) {
        List<Field> out = new ArrayList<>();
        int pos = 0;
        while (pos < b.length) {
            long key;
            long[] r = readVarint(b, pos);
            if (r == null) break;
            key = r[0];
            pos = (int) r[1];
            int no = (int) (key >>> 3);
            int wire = (int) (key & 7);
            Field f = new Field();
            f.no = no;
            f.wire = wire;
            if (wire == 0) {
                r = readVarint(b, pos);
                if (r == null) break;
                f.v = r[0];
                pos = (int) r[1];
            } else if (wire == 2) {
                r = readVarint(b, pos);
                if (r == null) break;
                int len = (int) r[0];
                pos = (int) r[1];
                if (pos + len > b.length) break;
                f.buf = new byte[len];
                System.arraycopy(b, pos, f.buf, 0, len);
                pos += len;
            } else if (wire == 5) {
                if (pos + 4 > b.length) break;
                pos += 4;
                continue;
            } else if (wire == 1) {
                if (pos + 8 > b.length) break;
                pos += 8;
                continue;
            } else break;
            out.add(f);
        }
        return out;
    }

    static long[] readVarint(byte[] b, int pos) {
        long v = 0;
        int shift = 0;
        while (pos < b.length) {
            int x = b[pos++] & 0xFF;
            v |= (long) (x & 0x7F) << shift;
            if ((x & 0x80) == 0) return new long[]{v, pos};
            shift += 7;
            if (shift > 63) return null;
        }
        return null;
    }

    static String str(List<Field> l, int no) {
        for (Field f : l) {
            if (f.no == no && f.wire == 2 && f.buf != null)
                return new String(f.buf, java.nio.charset.StandardCharsets.UTF_8);
        }
        return "";
    }

    static byte[] bytes(List<Field> l, int no) {
        for (Field f : l) if (f.no == no && f.wire == 2) return f.buf;
        return null;
    }

    static long num(List<Field> l, int no) {
        for (Field f : l) if (f.no == no && f.wire == 0) return f.v;
        return 0;
    }

    static byte[] gunzip(byte[] in) throws Exception {
        GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(in));
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = gz.read(b)) > 0) bo.write(b, 0, n);
        gz.close();
        return bo.toByteArray();
    }

    static String md5hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static String msg(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    static class Resp {
        int code = -1;
        String body = "";
        String cookies = "";
        String location = "";
    }

    static Resp req(String url, Map<String, String> headers, String ua, boolean follow) {
        HttpURLConnection con = null;
        Resp r = new Resp();
        try {
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(10000);
            con.setReadTimeout(12000);
            con.setRequestProperty("User-Agent", ua);
            con.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                con.setRequestProperty(e.getKey(), e.getValue());
            con.setInstanceFollowRedirects(follow);
            r.code = con.getResponseCode();
            StringBuilder ck = new StringBuilder();
            Map<String, List<String>> hd = con.getHeaderFields();
            for (Map.Entry<String, List<String>> e : hd.entrySet()) {
                String k = e.getKey();
                if (k == null || e.getValue() == null) continue;
                if (k.equalsIgnoreCase("Set-Cookie")) {
                    for (String v : e.getValue()) {
                        if (ck.length() > 0) ck.append("; ");
                        ck.append(v);
                    }
                } else if (k.equalsIgnoreCase("Location")) {
                    r.location = e.getValue().get(0);
                }
            }
            r.cookies = ck.toString();
            InputStream is = r.code >= 400 ? con.getErrorStream() : con.getInputStream();
            if (is != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = is.read(b)) > 0) bo.write(b, 0, n);
                is.close();
                r.body = new String(bo.toByteArray(), "UTF-8");
            }
        } catch (Exception e) {
            r.code = -1;
        } finally {
            if (con != null) con.disconnect();
        }
        return r;
    }

    static String http(String url, Map<String, String> headers, String ua) {
        Resp r = req(url, headers, ua, true);
        if (r.body != null && !r.body.isEmpty()) return r.body;
        return null;
    }

    // ============================ 签名（WebView 内运行官方签名脚本） ============================

    static class Signer {
        private static WebView wv;
        private static volatile boolean loading = false;
        private static final CountDownLatch READY = new CountDownLatch(1);
        private static volatile String result = "";
        private static volatile CountDownLatch wait;

        static String sign(Context c, final String md5) {
            final Context app = c.getApplicationContext();
            if (wv == null) init(app);
            try {
                if (!READY.await(20, TimeUnit.SECONDS)) return "";
            } catch (InterruptedException ignored) {}
            final CountDownLatch latch = new CountDownLatch(1);
            wait = latch;
            result = "";
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    wv.evaluateJavascript("(function(){try{return String(get_sign(" + JSONObject.quote(md5) + ")||\"\");}catch(e){return \"\";}})()",
                            value -> {
                                try {
                                    if (value != null && value.length() > 1 && value.startsWith("\"")) {
                                        result = new org.json.JSONArray("[" + value + "]").optString(0, "");
                                    } else {
                                        result = value == null ? "" : value;
                                    }
                                } catch (Exception e) {
                                    result = "";
                                }
                                latch.countDown();
                            });
                } catch (Throwable e) {
                    latch.countDown();
                }
            });
            try {
                latch.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            return result;
        }

        private static synchronized void init(Context c) {
            if (wv != null || loading) return;
            loading = true;
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    WebView w = new WebView(c);
                    w.getSettings().setJavaScriptEnabled(true);
                    w.getSettings().setDomStorageEnabled(true);
                    w.addJavascriptInterface(new Object() {
                        @android.webkit.JavascriptInterface
                        public void onReady() { READY.countDown(); }
                    }, "xb");
                    w.loadUrl("file:///android_asset/sign.html");
                    wv = w;
                } catch (Throwable e) {
                    loading = false;
                }
            });
        }
    }
}
