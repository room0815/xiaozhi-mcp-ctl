package com.zhuyifeimeng.xiaozhimcp;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 在后台把界面拉起来。
 *
 * 安卓 10 起禁止后台应用直接 startActivity（BAL 限制），小智在后台说「打开微信」时
 * 原来的 startActivity 会被系统静默拦掉。这里按可靠性从高到低试三条路：
 * 1) 应用自己有可见界面 → 直接起；
 * 2) 已授予「显示在其他应用上层」（悬浮窗）→ 系统允许后台启动界面；
 * 3) 改用 PendingIntent 发送，并在安卓 14 上显式声明允许后台启动。
 */
public final class Launch {

    private Launch() {}

    /** 是否已授予「显示在其他应用上层」权限（后台启动界面、后台弹窗都靠它）。 */
    public static boolean overlay(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            return Settings.canDrawOverlays(c);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 打开系统的「显示在其他应用上层」授权页。 */
    public static void askOverlay(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable e) {
            Perms.openAppDetail(c);
        }
    }

    /**
     * 尽最大努力把 intent 对应的界面拉到前台。返回 false 表示所有路子都被系统挡了，
     * 调用方据此给出「去打开后台弹出界面」的提示，而不是假装已经打开了。
     */
    public static boolean go(Context c, Intent i) {
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

        if (c instanceof Activity) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    c.startActivity(i);
                    return true;
                } catch (Throwable ignored) {}
                sleep(200);
            }
        }

        // 关键：华为/EMUI 只认「本应用此刻有没有可见窗口」。没有就一律
        // Background activity start fail（allowBackgroundActivityStart: false），
        // 无障碍开着也不豁免。所以先挂一个 1 像素的隐形悬浮窗，再启动就放行了。
        boolean ghost = ghostOn(c);
        if (ghost) sleep(350);
        android.util.Log.i("WXTEST", "launch ghost=" + ghost + " overlay=" + overlay(c));
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    c.startActivity(i);
                    return true;
                } catch (Throwable ignored) {}
                sleep(250);
            }
        } finally {
            if (ghost) ghostOffLater(1500);
        }

        try {
            int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getActivity(c, (int) (System.nanoTime() % 2000), i, flag);
            if (Build.VERSION.SDK_INT >= 34) {
                android.os.Bundle opt = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        .toBundle();
                pi.send(c, 0, null, null, null, null, opt);
            } else {
                pi.send();
            }
            return true;
        } catch (Throwable ignored) {}

        try {
            c.startActivity(i);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    // ===================== 隐形悬浮窗（过「后台启动界面」限制） =====================

    private static View ghost;
    private static WindowManager ghostWm;

    /** 挂一个 1x1、全透明、不接收触摸的悬浮窗。返回是否成功挂上（不是自己挂的就当成功）。 */
    public static boolean ghostOn(final Context c) {
        if (!overlay(c)) return false;
        final boolean[] ok = {false};
        onMain(new Runnable() {
            public void run() {
                if (ghost != null) { ok[0] = true; return; }
                try {
                    WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
                    if (wm == null) return;
                    View v = new View(c);
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            1, 1,
                            Build.VERSION.SDK_INT >= 26
                                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                    : WindowManager.LayoutParams.TYPE_PHONE,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                            PixelFormat.TRANSLUCENT);
                    lp.alpha = 0.01f;
                    lp.gravity = Gravity.TOP | Gravity.START;
                    lp.x = 0;
                    lp.y = 0;
                    wm.addView(v, lp);
                    ghostWm = wm;
                    ghost = v;
                    ok[0] = true;
                } catch (Throwable ignored) {}
            }
        });
        return ok[0];
    }

    public static void ghostOff() {
        onMain(new Runnable() {
            public void run() {
                try {
                    if (ghost != null && ghostWm != null) ghostWm.removeView(ghost);
                } catch (Throwable ignored) {}
                ghost = null;
                ghostWm = null;
            }
        });
    }

    private static void ghostOffLater(long ms) {
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() { ghostOff(); }
        }, ms);
    }

    private static void onMain(final Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            public void run() {
                try {
                    r.run();
                } finally {
                    latch.countDown();
                }
            }
        });
        try { latch.await(2, TimeUnit.SECONDS); } catch (Throwable ignored) {}
    }

    /** 只是回到本应用自己（通知点进来那种），不需要绕限制。 */
    public static void self(Context c) {
        try {
            Intent i = new Intent(c, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable ignored) {}
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
