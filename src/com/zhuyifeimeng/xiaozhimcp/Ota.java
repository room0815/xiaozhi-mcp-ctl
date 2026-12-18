package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 版本检查与在线更新（服务端部署在 app.workbuddy.host）。 */
public class Ota {

    public static final String DEFAULT_BASE = "https://xiaozhi-mcp-ctl-64079.app.workbuddy.host";
    /** 发布平台的分享码，接口请求需要带上它才能通过网关 */
    public static final String SHARE = "DVZKX5T6KN";

    public interface Cb {
        /** @param code 服务端最新版本号，用于记住「这个版本已经忽略过」 */
        void done(boolean hasNew, String name, String notes, int code, String err);
    }

    public interface Dcb {
        void done(File f, String err);
    }

    public static String base(Context c) {
        String s = c.getSharedPreferences("mcp", Context.MODE_PRIVATE).getString("ota_base", DEFAULT_BASE);
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    public static int code(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionCode;
        } catch (Throwable e) {
            return 1;
        }
    }

    public static String name(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName;
        } catch (Throwable e) {
            return "1.0.0";
        }
    }

    public static void check(Context c, Cb cb) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                HttpURLConnection con = (HttpURLConnection) new URL(base(app) + "/api/version?sharecode=" + SHARE).openConnection();
                con.setConnectTimeout(9000);
                con.setReadTimeout(9000);
                String body;
                try (InputStream is = con.getInputStream()) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) > 0) bo.write(b, 0, n);
                    body = new String(bo.toByteArray(), "UTF-8");
                }
                JSONObject j = new JSONObject(body);
                int remote = j.optInt("code", 0);
                String nm = j.optString("name", "");
                String notes = j.optString("notes", "");
                cb.done(remote > code(app), nm, notes, remote, null);
            } catch (Throwable e) {
                cb.done(false, "", "", 0, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }, "ota-check").start();
    }

    public static void download(Context c, Dcb cb) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            File dir = new File(app.getCacheDir(), "apk");
            if (!dir.exists()) dir.mkdirs();
            File out = new File(dir, "update.apk");
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(base(app) + "/api/download?sharecode=" + SHARE).openConnection();
                con.setConnectTimeout(12000);
                con.setReadTimeout(60000);
                con.setInstanceFollowRedirects(true);
                try (InputStream is = con.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = is.read(b)) > 0) fo.write(b, 0, n);
                }
                cb.done(out, null);
            } catch (Throwable e) {
                cb.done(null, e.getMessage() == null ? e.toString() : e.getMessage());
            } finally {
                if (con != null) con.disconnect();
            }
        }, "ota-dl").start();
    }

    public static void install(Context c, File f) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(ApkProv.uriFor(f), "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (Build.VERSION.SDK_INT >= 26) {
                if (!c.getPackageManager().canRequestPackageInstalls()) {
                    Intent s = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                    s.setData(Uri.parse("package:" + c.getPackageName()));
                    s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(s);
                    return;
                }
            }
            c.startActivity(i);
        } catch (Throwable e) {
            try {
                Intent s = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                s.setData(Uri.parse("package:" + c.getPackageName()));
                s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(s);
            } catch (Throwable ignored) {}
        }
    }
}
