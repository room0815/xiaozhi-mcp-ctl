package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 权限状态、权限引导入口，以及后台保活的逐项检查。 */
public class Perms {

    public static boolean has(Context c, String perm) {
        if (TextUtils.isEmpty(perm)) return true;
        if (Build.VERSION.SDK_INT < 23) return true;
        if ("android.permission.POST_NOTIFICATIONS".equals(perm) && Build.VERSION.SDK_INT < 33) return true;
        try {
            return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 无障碍服务是否已在本应用上启用 */
    public static boolean a11yOn(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(s)) return false;
            String me = c.getPackageName() + "/" + Wx.class.getName();
            String me2 = c.getPackageName() + "/.Wx";
            String me3 = c.getPackageName() + "/" + c.getPackageName() + ".Wx";
            for (String part : s.split(":")) {
                if (part.equalsIgnoreCase(me) || part.equalsIgnoreCase(me2) || part.equalsIgnoreCase(me3)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean batteryOk(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean overlayOk(Context c) {
        return Launch.overlay(c);
    }

    public static String brand() {
        String s = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        if (s.contains("huawei") || s.contains("honor")) return "huawei";
        if (s.contains("xiaomi") || s.contains("redmi") || s.contains("poco")) return "xiaomi";
        if (s.contains("oppo") || s.contains("realme") || s.contains("oneplus")) return "oppo";
        if (s.contains("vivo") || s.contains("iqoo")) return "vivo";
        return "other";
    }

    public static String brandName() {
        switch (brand()) {
            case "huawei": return "华为 / 荣耀";
            case "xiaomi": return "小米 / Redmi";
            case "oppo": return "OPPO / 一加 / realme";
            case "vivo": return "vivo / iQOO";
            default: return "这台手机";
        }
    }

    /** 各厂商的电池/后台开关实际藏在哪儿，直接说清楚。 */
    public static String batteryTip(Context c) {
        switch (brand()) {
            case "huawei":
                return "华为 / 荣耀把「忽略电池优化」藏起来了，标准弹窗经常直接不出现，请手动开：\n"
                        + "设置 → 应用和服务 → 应用启动管理 → 找到「小智MCP控制台」→ 关掉「自动管理」，"
                        + "把「自启动」「关联启动」「后台活动」三个都打开。\n"
                        + "再到 设置 → 电池 → 更多电池设置，确认「休眠时始终保持网络连接」是开着的。";
            case "xiaomi":
                return "小米 / Redmi：设置 → 应用设置 → 应用管理 → 小智MCP控制台 → 省电策略 → 选「无限制」，"
                        + "再回到应用信息里允许「自启动」。";
            case "oppo":
                return "OPPO / 一加 / realme：设置 → 电池 → 应用耗电管理 → 小智MCP控制台 → 允许后台运行，"
                        + "再在「自启动」里允许本应用。";
            case "vivo":
                return "vivo / iQOO：设置 → 电池 → 后台耗电管理 → 小智MCP控制台 → 允许后台高耗电，"
                        + "再到 i 管家 → 应用管理 → 权限管理 → 自启动 里允许。";
            default:
                return "在打开的设置页里找到「小智MCP控制台」，把电池优化改成「不限制 / 允许后台活动」，"
                        + "并允许它自启动、被后台锁定时不要清理。";
        }
    }

    /** 厂商自启动/后台运行设置页的具体路径，给保活页当说明用。 */
    public static String autoStartPath() {
        switch (brand()) {
            case "huawei": return "应用启动管理 → 关掉「自动管理」，三个开关全开";
            case "xiaomi": return "应用管理 → 本应用 → 自启动 / 省电策略「无限制」";
            case "oppo": return "电池 → 应用耗电管理 → 允许后台运行 + 自启动";
            case "vivo": return "电池 → 后台耗电管理 → 允许后台高耗电 + 自启动";
            default: return "在电池/启动管理里允许本应用自启动、后台运行";
        }
    }

    public static void openA11y(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable ignored) {}
    }

    /**
     * 关闭电池优化。顺序很关键：
     * 1) 先要系统原生的「忽略电池优化」授权弹窗；
     * 2) 弹窗不存在（部分华为/荣耀被裁掉）→ 打开电池优化列表；
     * 3) 再不行 → 厂商的应用启动管理页；
     * 4) 最后 → 应用信息页。
     * 不用 resolveActivity 预判，因为厂商页面常不导出，反而会误判成不存在，直接 start 再捕获异常更准。
     */
    public static boolean askBattery(Context c) {
        if (batteryOk(c)) return true;
        if (start(c, new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:" + c.getPackageName())))) return true;
        if (openBatteryList(c)) return true;
        if (openAutoStartBool(c)) return true;
        openAppDetail(c);
        return false;
    }

    /** 直接打开系统的电池优化列表页（用户在列表里找到本应用改成「不限制」）。 */
    public static boolean openBatteryList(Context c) {
        return start(c, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    /** 打开厂商的「应用启动管理 / 受保护应用」页。没有对应页面就返回 false。 */
    public static boolean openAutoStartBool(Context c) {
        String b = brand();
        String[][] cands = {
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity"},
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.miui.securitycenter", "com.miui.powercenter.PowerSettings"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
                {"com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"},
        };
        // 先把本品牌的页面试一遍，再退回到其余机型（有些 ROM 借用别家的包名）
        for (int pass = 0; pass < 2; pass++) {
            for (String[] p : cands) {
                boolean mine = brandMatch(p[0], b);
                if ((pass == 0) != mine) continue;
                Intent i = new Intent();
                i.setClassName(p[0], p[1]);
                if (start(c, i)) return true;
            }
        }
        return false;
    }

    private static boolean brandMatch(String pkg, String brand) {
        String p = pkg.toLowerCase(Locale.ROOT);
        switch (brand) {
            case "huawei": return p.contains("huawei") || p.contains("hihonor");
            case "xiaomi": return p.contains("miui") || p.contains("xiaomi");
            case "oppo": return p.contains("coloros") || p.contains("oppo") || p.contains("oplus");
            case "vivo": return p.contains("vivo") || p.contains("iqoo");
            default: return false;
        }
    }

    private static boolean start(Context c, Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 通知被关掉后没法再用弹窗申请（安卓 13 起），只能引导到通知设置页打开。 */
    public static void openNotifySettings(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName());
                if (start(c, i)) return;
            }
        } catch (Throwable ignored) {}
        openAppDetail(c);
    }

    public static void openAppDetail(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable ignored) {}
    }

    public static void openAutoStart(Context c) {
        if (openAutoStartBool(c)) return;
        // 厂商页面都没有：退到电池优化列表，再退到应用信息页，至少让用户能手动找
        if (openBatteryList(c)) return;
        openAppDetail(c);
    }

    // ============================ 权限的中文名与提示文案 ============================

    public static String permName(String perm) {
        if (TextUtils.isEmpty(perm)) return "";
        switch (perm) {
            case "android.permission.SEND_SMS": return "发送短信";
            case "android.permission.READ_SMS": return "读取短信";
            case "android.permission.CALL_PHONE": return "拨打电话";
            case "android.permission.READ_CALL_LOG": return "通话记录";
            case "android.permission.READ_CONTACTS": return "通讯录";
            case "android.permission.CAMERA": return "相机（手电筒）";
            case "android.permission.POST_NOTIFICATIONS": return "通知";
            case "A11Y": return "无障碍服务";
            default: return perm;
        }
    }

    /**
     * 缺权限时回给小智的那句话。写清三件事：缺的是哪个权限、这是系统权限不是功能开关、
     * 具体该点哪里。用户照着念就能找到入口，不会再被一句含糊的「请进 APP 打开权限」卡住。
     */
    public static String needText(String what, String perm) {
        if ("A11Y".equals(perm)) {
            return "「" + what + "」没做成：这台手机还没开「无障碍服务」。"
                    + "请让用户打开「小智MCP控制台」→ 设置 → 权限设置 → 无障碍服务，"
                    + "在系统的无障碍列表里找到「小智控制台·微信自动操作」并打开，然后再说一次。";
        }
        String nm = permName(perm);
        return "「" + what + "」没做成：这台手机还没允许「" + nm + "」权限（这是系统权限，不是功能开关）。"
                + "请让用户打开「小智MCP控制台」→ 设置 → 权限设置，点「" + nm + "」这一项并在弹出的系统窗口里选「允许」；"
                + "也可以在系统设置 → 应用 → 小智MCP控制台 → 权限 里打开「" + nm + "」。开好再说一次就行。";
    }

    /** 权限清单：key、名称、说明。kind 区分普通运行时权限与几种特殊权限。 */
    public static class Item {
        public String perm, name, desc;
        public boolean a11y;
        /** 0 运行时权限，1 无障碍，2 悬浮窗（后台弹出界面），3 安装未知应用，4 安装时自动授予 */
        public int kind;

        public Item(String perm, String name, String desc) {
            this(perm, name, desc, 0);
        }

        public Item(String perm, String name, String desc, int kind) {
            this.perm = perm; this.name = name; this.desc = desc; this.kind = kind;
            this.a11y = kind == 1;
        }

        public boolean ok(Context c) {
            switch (kind) {
                case 1: return Perms.a11yOn(c);
                case 2: return Launch.overlay(c);
                case 3: return Perms.canInstall(c);
                case 4: return true;
                default: return Perms.has(c, perm);
            }
        }
    }

    /** 能不能装更新包（安卓 8 起要单独允许「安装未知应用」）。 */
    public static boolean canInstall(Context c) {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return c.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 权限页的完整清单：小智能用到的每一项都在这里，包括那些「安装时就自动给了、
     * 但系统设置里仍然能看到」的普通权限（比如查看已安装应用）。
     * 少列一项，用户就会在某个功能失败时找不到原因。
     */
    public static List<Item> items() {
        List<Item> l = new ArrayList<>();
        l.add(new Item("android.permission.SEND_SMS", "发送短信", "让小智按你的口述替你发短信"));
        l.add(new Item("android.permission.READ_SMS", "读取短信", "念出最近收到的短信内容"));
        l.add(new Item("android.permission.CALL_PHONE", "拨打电话", "说出号码或联系人直接拨出"));
        l.add(new Item("android.permission.READ_CALL_LOG", "通话记录", "查询最近谁给你打过电话"));
        l.add(new Item("android.permission.READ_CONTACTS", "通讯录", "按姓名找到联系人的号码"));
        l.add(new Item("android.permission.READ_PHONE_STATE", "电话状态（双卡）", "读出卡1、卡2是哪家运营商，按你说的卡拨号"));
        l.add(new Item("android.permission.CAMERA", "相机（手电筒）", "开关手电筒需要用到的权限"));
        l.add(new Item("android.permission.POST_NOTIFICATIONS", "通知", "常驻后台时显示运行状态、收到权限提醒"));
        l.add(new Item("A11Y", "无障碍服务", "在微信里自动搜索联系人、发送消息，读屏文字、回桌面", 1));
        l.add(new Item("android.permission.QUERY_ALL_PACKAGES", "查看已安装应用", "找出手机上的应用并打开、关闭；安卓 11 起不声明就只能看到一部分应用", 4));
        l.add(new Item("android.permission.SYSTEM_ALERT_WINDOW", "后台弹出界面", "在后台把小智要的应用拉到前台，不被系统拦掉", 2));
        l.add(new Item("android.permission.REQUEST_INSTALL_PACKAGES", "安装应用更新", "下载新版本后拉起安装界面", 3));
        l.add(new Item("", "网络、前台服务与震动", "联网搜索、保持小智长连接、常驻通知、操作震动反馈", 4));
        return l;
    }

    // ============================ 后台保活逐项检查 ============================

    public static class Keep {
        public String title, desc, path;
        public int state; // 1 已就绪，2 未完成，0 拿不到状态只能手动确认
        public int kind;  // 1 电池优化 2 自启动 3 后台弹出界面 4 通知 5 只读提示

        public Keep(int kind, String title, String desc, String path, int state) {
            this.kind = kind; this.title = title; this.desc = desc; this.path = path; this.state = state;
        }
    }

    public static List<Keep> keeps(Context c) {
        List<Keep> l = new ArrayList<>();
        l.add(new Keep(1, "电池优化",
                batteryOk(c) ? "系统已允许本应用后台运行" : "不关它，息屏后系统会把后台连接掐掉",
                batteryOk(c) ? "" : "打开系统的电池优化授权", batteryOk(c) ? 1 : 2));
        l.add(new Keep(2, "应用自启动 / 后台运行",
                brandName() + "需要在厂商页面里单独允许本应用",
                autoStartPath(), 0));
        l.add(new Keep(3, "后台弹出界面（显示在其他应用上层）",
                overlayOk(c) ? "已允许，后台也能打开应用、出手电筒" : "不允许的话，后台让小智「打开微信」会被系统拦住",
                overlayOk(c) ? "" : "打开系统里本应用的悬浮窗开关", overlayOk(c) ? 1 : 2));
        boolean no = Perms.has(c, "android.permission.POST_NOTIFICATIONS");
        l.add(new Keep(4, "通知权限",
                no ? "已允许，常驻通知看得见" : "关掉后看不到后台运行状态，也没法收到权限提醒",
                no ? "" : "在通知设置里允许本应用通知", no ? 1 : 2));
        return l;
    }

    /** 还没弄好的项数（自启动那项拿不到状态，不计入）。 */
    public static int keepMissing(Context c) {
        int n = 0;
        for (Keep k : keeps(c)) if (k.state == 2) n++;
        return n;
    }
}
