package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个智能体 = 一条指向小智官方 MCP 接入点的长连接。
 * 手机端在协议里扮演 MCP Server：应答 initialize、提供 tools/list、执行 tools/call。
 */
public class Mcp {

    public static final int IDLE = 0, CONNECTING = 1, ONLINE = 2, ERROR = 3;

    public interface Obs {
        void onState(String agentId, int state, String msg);

        void onLog(String agentId, String line);
    }

    private static final List<Obs> OBSS = new ArrayList<>();
    private static final Map<String, Mcp> LIVE = new HashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static synchronized void watch(Obs o) {
        if (!OBSS.contains(o)) OBSS.add(o);
    }

    public static synchronized void unwatch(Obs o) {
        OBSS.remove(o);
    }

    public static synchronized Mcp of(String id) {
        return LIVE.get(id);
    }

    /** 当前所有存活的连接（网络变化时统一 kick 用）。 */
    public static synchronized java.util.Collection<Mcp> all() {
        return new ArrayList<>(LIVE.values());
    }

    public static synchronized Mcp ensure(Context c, Store.Agent a) {
        Mcp m = LIVE.get(a.id);
        if (m == null) {
            m = new Mcp(c.getApplicationContext(), a);
            LIVE.put(a.id, m);
            m.start();
        }
        return m;
    }

    public static synchronized void drop(String id) {
        Mcp m = LIVE.remove(id);
        if (m != null) m.stop();
    }

    public static synchronized void dropAll() {
        for (Mcp m : LIVE.values()) m.stop();
        LIVE.clear();
    }

    public static int stateOf(String id) {
        Mcp m = of(id);
        return m == null ? IDLE : m.state;
    }

    public static String errOf(String id) {
        Mcp m = of(id);
        return m == null ? "" : m.lastMsg;
    }

    private final Context ctx;
    private final Store.Agent agent;
    private volatile Ws ws;
    private volatile boolean run = true;
    private volatile int state = IDLE;
    private volatile String lastMsg = "";
    private volatile long backoff = 700;
    private int reqId = 1;
    private Thread hb;                       // 心跳线程：保活 + 发现假死连接
    private volatile boolean hbRun = false;
    private volatile int hbGen = 0;          // 心跳线程代际：重建时让旧线程自然退出，避免并存
    private volatile int failStreak = 0;     // 连续建连失败次数：太多就重建整条链路
    private volatile long lastLostSendKick = 0; // 报文丢失触发重连的节流时间戳
    private final java.util.Random rnd = new java.util.Random();
    private final List<String> logs = Collections.synchronizedList(new ArrayList<String>());

    private Mcp(Context c, Store.Agent a) {
        ctx = c;
        agent = a;
    }

    public Store.Agent agent() {
        return agent;
    }

    public List<String> logs() {
        synchronized (logs) { return new ArrayList<>(logs); }
    }

    public int state() {
        return state;
    }

    public String lastMsg() {
        return lastMsg;
    }

    public synchronized void start() {
        if (!run) return;
        stop();
        run = true;
        setState(CONNECTING, "正在连接");
        Thread t = new Thread(this::loop, "mcp-" + agent.id);
        t.setDaemon(true);
        t.start();
        spawnHeartbeat();
    }

    /** 起一条带代际标记的心跳线程；重建时递增代际，旧线程下个周期自行退出。 */
    private synchronized void spawnHeartbeat() {
        hbRun = true;
        final int gen = ++hbGen;
        hb = new Thread(() -> heartbeat(gen), "hb-" + agent.id + "-" + gen);
        hb.setDaemon(true);
        hb.start();
    }

    public synchronized void stop() {
        run = false;
        hbRun = false;
        hbGen++;                       // 让任何存活的心跳线程失效
        if (hb != null) { hb.interrupt(); hb = null; }
        if (ws != null) {
            ws.close();
            ws = null;
        }
        setState(IDLE, "已断开");
    }

    /**
     * 心跳保活 + 假死检测。
     *
     * 设计要点（避免「越优化越不稳」）：
     * 1. 每 10 秒发一次 ping 保活。ping 走 Ws 的同步写入，socket 真断了会立刻抛异常，
     *    由 Ws.sendFrame 自行关闭并标记 closed —— 这是最可靠的死链信号，不依赖服务端回 pong。
     * 2. 不再用「ping 后 3 秒有没有回音」累加 miss 来杀连接：小智服务端大量时间是静默的、
     *    也不保证回 pong，原来的判据会把健康连接周期性误杀，反而制造重连风暴。
     * 3. 「长时间无任何入站」放宽到 60 秒才兜底判定假死，只拦真正的半开死链。
     * 4. 网络切换由 Ctl 的 NetworkCallback 直接 kick()，比心跳轮询快得多。
     */
    private void heartbeat(int gen) {
        while (run && hbRun && gen == hbGen) {
            try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
            if (!run || !hbRun || gen != hbGen) return;
            Ws w = ws;
            if (w == null) continue;
            // 连接已被对端/写线程关闭：交给 loop 走重连，不做多余动作
            if (!w.isOpen()) continue;
            // 兜底：60 秒完全收不到任何数据，基本可判定半开死链
            if (System.currentTimeMillis() - w.lastIn() > 60000) {
                log("连接假死（60 秒无入站数据），主动重连");
                try { w.close(); } catch (Throwable ignored) {}
                continue;
            }
            // ping 保活：写入失败会由 Ws 自行关闭连接，下个周期 isOpen() 即为 false
            try { w.sendPing(new byte[]{(byte) 1}); } catch (Throwable ignored) {}
        }
    }

    /**
     * 供网络恢复/后台回到前台时调用：立刻打断当前连接，进入快速重连。
     * 网络切换后旧 socket 往往处于半开状态，靠心跳要等十几秒，直接 kick 快得多。
     */
    public void kick() {
        if (!run) return;
        // 无论当前有没有连接，都把退避压回最小值：网络刚恢复时要立刻重连，
        // 不能还按之前积累到 8 秒的退避慢慢等。
        backoff = 700;
        failStreak = 0;
        lastLostSendKick = System.currentTimeMillis();
        Ws w = ws;
        if (w != null && w.isOpen()) {
            log("网络变化，强制重连");
            try { w.close(); } catch (Throwable ignored) {}
        }
    }

    private void loop() {
        while (run) {
            try {
                Map<String, String> h = new HashMap<>();
                h.put("Origin", "https://xiaozhi.me");
                ws = new Ws(agent.url, h, new Ws.L() {
                    @Override public void onOpen() {
                        log("已连接到小智 MCP 接入点");
                        setState(CONNECTING, "已连接，等待握手");
                        backoff = 700;
                        failStreak = 0;
                    }

                    @Override public void onText(String s) {
                        handle(s);
                    }

                    @Override public void onBinary(byte[] b) {}

                    @Override public void onClose(String why) {
                        lastMsg = why;
                        if (run) setState(ERROR, why);
                        log("连接断开：" + why);
                    }
                });
                ws.connect();
            } catch (Throwable e) {
                lastMsg = e.getMessage() == null ? e.toString() : e.getMessage();
                if (run) setState(ERROR, lastMsg);
                log("连接异常：" + lastMsg);
            }
            if (!run) break;
            failStreak++;
            // 重连退避：翻倍 + 抖动。抖动避免多个智能体同时重连、在弱网下互相踩踏。
            long wait = backoff + (long) (rnd.nextDouble() * Math.min(backoff, 1200));
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ignored) {}
            // 重连要快：网络刚恢复、服务器刚缓过来的时候，用户其实还站在那儿等指令
            backoff = Math.min(backoff * 2, 8000);
            // 连续失败很多次：整条链路可能已经卡住（线程异常、DNS 缓存等），
            // 复位退避并重建心跳线程，给一次干净的重来机会。
            if (failStreak >= 12) {
                log("连续重连失败，重建连接链路");
                failStreak = 0;
                backoff = 700;
                if (hb != null) { hb.interrupt(); hb = null; }
                spawnHeartbeat();
            }
            if (run) {
                setState(CONNECTING, "正在重连");
                log("重连中…");
            }
        }
    }

    private void handle(String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            String method = o.optString("method", "");
            Object id = o.opt("id");
            if (!method.isEmpty()) {
                log("← " + method);
                if ("initialize".equals(method)) {
                    JSONObject r = new JSONObject();
                    r.put("protocolVersion", o.optJSONObject("params") != null
                            ? o.optJSONObject("params").optString("protocolVersion", "2024-11-05")
                            : "2024-11-05");
                    JSONObject caps = new JSONObject();
                    JSONObject tools = new JSONObject();
                    tools.put("listChanged", false);
                    caps.put("tools", tools);
                    r.put("capabilities", caps);
                    JSONObject info = new JSONObject();
                    info.put("name", "xiaozhi-phone-ctl");
                    info.put("version", Ota.name(ctx));
                    r.put("serverInfo", info);
                    // 总规则随握手一起下发：这些操作是在用户手机上真实发生的，不是模型自己做的
                    r.put("instructions", Tools.RULES);
                    reply(id, r);
                    setState(ONLINE, "已就绪 · " + agent.onCount() + " 项能力");
                } else if ("notifications/initialized".equals(method)) {
                    setState(ONLINE, "已就绪 · " + agent.onCount() + " 项能力");
                } else if ("tools/list".equals(method)) {
                    JSONObject r = new JSONObject();
                    // 每次都读最新开关：用户刚在手机上打开「拍照识别/精准点击」，
                    // 不必重连就能在小智这边看到工具。
                    Store.Agent cur = Store.byId(ctx, agent.id);
                    r.put("tools", Tools.toolsJson(cur == null ? agent : cur));
                    reply(id, r);
                } else if ("tools/call".equals(method)) {
                    onCall(id, o.optJSONObject("params"));
                } else if ("ping".equals(method)) {
                    reply(id, new JSONObject());
                } else if (method.startsWith("notifications/")) {
                    // 通知无需应答
                } else {
                    error(id, -32601, "未实现的方法：" + method);
                }
            } else if (o.has("result") || o.has("error")) {
                // 平台对我们请求的应答：保持在线状态
                setState(ONLINE, "已就绪 · " + agent.onCount() + " 项能力");
            }
        } catch (Exception e) {
            log("报文解析失败：" + e.getMessage());
        }
    }

    private void onCall(Object id, JSONObject params) {
        final String name = params == null ? "" : params.optString("name", "");
        JSONObject args = params == null ? null : params.optJSONObject("arguments");
        final JSONObject a = args == null ? new JSONObject() : args;
        // 带进度令牌的话先把「已收到、正在做」告诉小智，它可以先应一句，别让用户干等
        Object tok = null;
        if (params != null) {
            JSONObject meta = params.optJSONObject("_meta");
            if (meta != null) tok = meta.opt("progressToken");
        }
        final Object pt = tok;
        final long t0 = System.currentTimeMillis();
        log("→ 调用 " + name);
        if (pt != null) progress(pt, 0, 100, "已收到，正在手机上执行…");
        new Thread(() -> {
            String text;
            boolean bad = false;
            try {
                text = Tools.exec(ctx, agent, name, a, id);
            } catch (Tools.Denied d) {
                // 返回给小智的文案写清「缺的是哪个系统权限、该点哪里」，
                // 同时在通知栏提醒用户，不至于只听到一句含糊的「请进 APP 打开权限」。
                text = Perms.needText(d.getMessage(), d.perm);
                bad = true;
                Ctl.alert(ctx, "小智想替你「" + d.getMessage() + "」",
                        "还差一步允许，点这里去打开");
            } catch (Throwable e) {
                text = "执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                bad = true;
            }
            long cost = System.currentTimeMillis() - t0;
            if (pt != null) progress(pt, 100, 100, "已完成");
            try {
                JSONObject r = new JSONObject();
                JSONArray arr = new JSONArray();
                JSONObject c = new JSONObject();
                c.put("type", "text");
                c.put("text", text);
                arr.put(c);
                r.put("content", arr);
                r.put("isError", bad);
                reply(id, r);
                log("✓ " + name + " 用了 " + cost + "ms，回话 "
                        + (text.length() > 60 ? text.substring(0, 60) + "…" : text));
            } catch (Exception ignored) {}
        }, "mcp-call").start();
    }

    /** 给平台发一条进度通知（只在请求带了 progressToken 时发）。 */
    private void progress(Object token, int cur, int total, String msg) {
        try {
            JSONObject n = new JSONObject();
            n.put("jsonrpc", "2.0");
            n.put("method", "notifications/progress");
            JSONObject p = new JSONObject();
            p.put("progressToken", token);
            p.put("progress", cur);
            p.put("total", total);
            p.put("message", msg);
            n.put("params", p);
            send(n.toString());
        } catch (Throwable ignored) {}
    }

    private void reply(Object id, JSONObject result) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            if (id != null) o.put("id", id);
            o.put("result", result);
            send(o.toString());
        } catch (Exception ignored) {}
    }

    private void error(Object id, int code, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            if (id != null) o.put("id", id);
            JSONObject e = new JSONObject();
            e.put("code", code);
            e.put("message", msg);
            o.put("error", e);
            send(o.toString());
        } catch (Exception ignored) {}
    }

    private void send(String s) {
        Ws w = ws;
        if (w != null && w.isOpen()) {
            w.sendText(s);
        } else {
            // 连接未就绪时记一条日志并轻踢链路，但要节流：
            // 握手瞬间或重连过程中常有多条报文同时到达，逐条 kick 会反复打断链路，
            // 反而让连接一直建不起来。3 秒内最多触发一次。
            long now = System.currentTimeMillis();
            if (now - lastLostSendKick > 3000) {
                lastLostSendKick = now;
                log("连接未就绪，触发重连");
                kick();
            }
        }
    }

    private void setState(int st, String msg) {
        // 同一条状态不重复上报：以前每收到一条报文就重画一次界面、刷一次通知，
        // 主线程一忙，无障碍手势和节点查询就跟着变慢。
        if (st == state && (msg == null || msg.equals(lastMsg))) return;
        state = st;
        if (msg != null) lastMsg = msg;
        final int fst = st;
        final String fm = lastMsg;
        MAIN.post(() -> {
            synchronized (Mcp.class) {
                for (Obs o : new ArrayList<>(OBSS)) {
                    try { o.onState(agent.id, fst, fm); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void log(String line) {
        logs.add(line);
        while (logs.size() > 40) logs.remove(0);
        final String f = line;
        MAIN.post(() -> {
            synchronized (Mcp.class) {
                for (Obs o : new ArrayList<>(OBSS)) {
                    try { o.onLog(agent.id, f); } catch (Throwable ignored) {}
                }
            }
        });
    }
}
