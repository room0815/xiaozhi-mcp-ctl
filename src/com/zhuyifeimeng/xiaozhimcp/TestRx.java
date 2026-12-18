package com.zhuyifeimeng.xiaozhimcp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 只在调试包里干活：通过 adb 广播触发一次真实的微信发送，结果打到日志。
 *
 * adb shell am broadcast -a com.zhuyifeimeng.xiaozhimcp.TEST \
 *     --es c 阳光男孩 --es m 测试消息
 *
 * 正式包里 BuildConfig.DEBUG 为 false，这个接收器收到什么都不会做。
 */
public class TestRx extends BroadcastReceiver {

    public static final String ACTION = "com.zhuyifeimeng.xiaozhimcp.TEST";

    @Override
    public void onReceive(Context c, Intent i) {
        // 正式包默认不响应；要实测时加 --es t ok 才放行，免得平时误触发。
        if (!BuildConfig.DEBUG && !"ok".equals(i.getStringExtra("t"))) return;
        final String ct = i.getStringExtra("c");
        final String mg = i.getStringExtra("m");
        final String wh = i.getStringExtra("w");

        // 自测某个接口：--es tool 联网搜索 --es q 华为充电宝
        // 微信：--es tool 微信发消息 --es c 阳光男孩 --es m 测试消息 [--es w 微信2]
        final String tool = i.getStringExtra("tool");
        // 内部计时：--es tool bench，只量「扫微信/读分身」的耗时，不碰屏幕
        // 真机验证回首页：--es tool gohome
        if ("gohome".equals(tool)) {
            new Thread(() -> {
                String r = Wx.testGoHome(c.getApplicationContext());
                dump(c.getApplicationContext(), "GOHOME " + r);
            }, "gohome-test").start();
            return;
        }
        if ("ime".equals(tool)) {
            String r = Wx.testIme(c.getApplicationContext(), mg);
            dump(c.getApplicationContext(), "IME " + r);
            return;
        }
        if ("imeback".equals(tool)) {
            String r = Wx.testImeBack(c.getApplicationContext());
            dump(c.getApplicationContext(), "IMEBACK " + r);
            return;
        }
        if ("bench".equals(tool)) {
            final Context app = c.getApplicationContext();
            new Thread(() -> {
                Wx.dropVariants();
                long t0 = android.os.SystemClock.uptimeMillis();
                int n1 = Wx.variants(app).size();
                long c1 = android.os.SystemClock.uptimeMillis() - t0;
                long t1 = android.os.SystemClock.uptimeMillis();
                for (int k = 0; k < 5; k++) Wx.variants(app);
                long c2 = android.os.SystemClock.uptimeMillis() - t1;
                t1 = android.os.SystemClock.uptimeMillis();
                int clone = Wx.cloneCount(app);
                long c3 = android.os.SystemClock.uptimeMillis() - t1;
                dump(app, "BENCH 冷扫 " + c1 + "ms(" + n1 + "个) / 缓存后5次 " + c2
                        + "ms / cloneCount " + c3 + "ms=" + clone
                        + " / a11y=" + Perms.a11yOn(app));
            }, "bench").start();
            return;
        }
        if (tool != null) {
            final String q = i.getStringExtra("q");
            new Thread(() -> {
                try {
                    org.json.JSONObject a = new org.json.JSONObject();
                    if (q != null) a.put("query", q);
                    if (i.getStringExtra("c") != null) a.put("contact", i.getStringExtra("c"));
                    if (i.getStringExtra("m") != null) a.put("message", i.getStringExtra("m"));
                    if (i.getStringExtra("w") != null) a.put("which", i.getStringExtra("w"));
                    long t0 = System.currentTimeMillis();
                    String r = Tools.raw(c.getApplicationContext(), tool, a);
                    dump(c.getApplicationContext(), "TOOL " + tool + " (" + (System.currentTimeMillis() - t0) + "ms)\n" + r);
                } catch (Throwable e) {
                    dump(c.getApplicationContext(), "TOOL 异常 " + e);
                }
            }, "tool-test").start();
            return;
        }

        if (ct == null || mg == null) {
            Log.i("WXTEST", "缺少 c/m 参数");
            return;
        }
        final Context app = c.getApplicationContext();
        Log.i("WXTEST", "开始 contact=" + ct + " which=" + wh);
        new Thread(() -> {
            Wx.Result r;
            try {
                r = Wx.send(app, ct, mg, wh, 45000);
            } catch (Throwable e) {
                dump(app, "异常 " + e);
                return;
            }
            dump(app, "code=" + r.code + " text=" + r.text);
        }, "wx-test-rx").start();
    }

    /** 结果同时落盘：后台触发时不看屏幕、不抓 logcat 也能取到（adb shell run-as 包名 cat files/tooltest.log）。 */
    private static void dump(Context cx, String s) {
        Log.i("WXTEST", s);
        try {
            java.io.File f = new java.io.File(cx.getFilesDir(), "tooltest.log");
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, true);
            o.write((new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
                    .format(new java.util.Date()) + " " + s + "\n").getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {}
    }
}
