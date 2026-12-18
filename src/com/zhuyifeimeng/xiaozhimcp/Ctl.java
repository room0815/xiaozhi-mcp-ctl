package com.zhuyifeimeng.xiaozhimcp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.util.List;

/** 前台服务：让 MCP 长连接在后台活下去。 */
public class Ctl extends Service {

    static final String CH_ID = "ctl";
    static final String CH_ALERT = "alert";
    static final int NOTE_ID = 1001, ALERT_ID = 1002;
    static volatile boolean alive = false;

    private android.os.PowerManager.WakeLock wl;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private static long noteAt = 0L;

    private android.net.ConnectivityManager.NetworkCallback netCb;
    private android.net.ConnectivityManager cm;

    /** 网络恢复/切换时调用：让所有还在的智能体立刻重连（旧 socket 多半已半开）。 */
    static void kickAll() {
        for (Mcp m : new java.util.ArrayList<>(Mcp.all())) m.kick();
    }

    /**
     * 需要用户动手的事（权限没给、系统拦住了后台操作）用一条普通通知提醒，
     * 点一下直接回到应用。比只在小智的回复里念一句「请进 APP 打开权限」清楚得多。
     */
    static void alert(Context c, String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH_ALERT, "需要你处理的事",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setShowBadge(true);
                ch.enableVibration(true);
                nm.createNotificationChannel(ch);
            }
            Intent i = new Intent(c, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getActivity(c, 1, i, flag);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CH_ALERT) : new Notification.Builder(c);
            nm.notify(ALERT_ID, b.setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build());
        } catch (Throwable ignored) {}
    }

    public static void ensure(Context c) {
        if (alive) {
            sync(c);
            return;
        }
        try {
            Intent i = new Intent(c, Ctl.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {}
    }

    /** 按配置重新连/断所有智能体（只连自动连接的） */
    public static void sync(Context c) {
        c.getApplicationContext();
        List<Store.Agent> list = Store.load(c);
        for (Store.Agent a : list) {
            if (a.auto && !a.url.trim().isEmpty()) {
                Mcp m = Mcp.of(a.id);
                if (m == null) Mcp.ensure(c, a);
                else if (m.state() == Mcp.IDLE) m.start();
            } else {
                Mcp.drop(a.id);
            }
        }
        if (alive) updateNote(c, list);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        alive = true;
        channel();
        startForeground(NOTE_ID, note("正在待命", 0));
        keepAwake();
        watchNetwork();
        sync(getApplicationContext());
    }

    /**
     * 监听网络恢复与 WiFi↔流量切换：这是后台长连接最容易掉的场景。
     * 系统把 socket 悄悄断掉后端上毫无察觉，用户对着小智说话半天没反应。
     * 这里在网络可用时立刻 kick 所有连接，让它快速重建。
     */
    private void watchNetwork() {
        try {
            cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            // registerDefaultNetworkCallback 注册后会立刻回调一次当前网络。
            // 那不是「网络恢复」，若此时正连着会白白踢断一次。用时间窗忽略启动瞬间的首次回调。
            final long registeredAt = System.currentTimeMillis();
            netCb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) {
                    if (System.currentTimeMillis() - registeredAt < 2500) return;
                    kickAll();
                    Dy.kick();   // 弹幕走的是另一条 WebSocket，网络切换时同样要立刻重连
                }
                @Override public void onLost(android.net.Network network) {
                    // 断网时不急着动，等 onAvailable 再重连，避免无谓重试
                }
            };
            cm.registerDefaultNetworkCallback(netCb);
        } catch (Throwable ignored) {}
    }

    private void unwatchNetwork() {
        try { if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb); } catch (Throwable ignored) {}
        cm = null;
        netCb = null;
    }

    /**
     * 拿着不睡：小智发过来的指令要「立刻」执行，手机一进浅睡，长连接就会被挂起，
     * 表现就是「说完了，手机半天没动静」。这是后台保活的一部分，跟着前台服务进出。
     */
    private void keepAwake() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "xiaozhi:mcp");
                wl.setReferenceCounted(false);
                wl.acquire();
            }
        } catch (Throwable ignored) {}
        try {
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xiaozhi:mcp");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        alive = true;
        sync(getApplicationContext());
        return START_STICKY;
    }

    /**
     * 用户把应用从「最近任务」划掉时系统会连带杀掉服务。用 startForegroundService 立刻拉回，
     * 保住小智长连接 —— 否则一划掉就断线，用户再说话就没有回应。
     * 部分国产 ROM 会拦后台自启，这里只是尽最大努力，拦不住也不影响前台正常使用。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            Intent i = new Intent(this, Ctl.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        alive = false;
        unwatchNetwork();
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
        Mcp.dropAll();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void channel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, "小智连接状态", NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private Notification note(String text, int online) {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, flag);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CH_ID);
        else b = new Notification.Builder(this);
        return b.setContentTitle(text)
                .setContentText(online > 0 ? online + " 个智能体已连接，对着小智说话就能操控手机" : "等待智能体连接")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    static void updateNote(Context c, List<Store.Agent> list) {
        if (!alive) return;
        // 状态回调很密，通知栏没必要跟着抖：1.5 秒内只刷一次
        long now = System.currentTimeMillis();
        if (now - noteAt < 1500) return;
        noteAt = now;
        int online = 0;
        for (Store.Agent a : list) if (Mcp.stateOf(a.id) == Mcp.ONLINE) online++;
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            Intent i = new Intent(c, MainActivity.class);
            int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getActivity(c, 0, i, flag);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(c, CH_ID);
            else b = new Notification.Builder(c);
            Notification n = b.setContentTitle(online > 0 ? "小智控制台运行中" : "小智控制台待连接")
                    .setContentText(online > 0 ? online + " 个智能体在线，可接受语音指令" : "去添加一个智能体接入点")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            nm.notify(NOTE_ID, n);
        } catch (Throwable ignored) {}
    }
}
