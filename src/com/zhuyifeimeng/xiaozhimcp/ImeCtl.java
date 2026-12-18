package com.zhuyifeimeng.xiaozhimcp;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

/**
 * 用无障碍权限静默切换输入法（无需 root、不弹系统选择器）。
 *
 * 依据 Android 官方 API（API 28+）：
 * - AccessibilityService.SoftKeyboardController.setInputMethodEnabled(imeId, true)
 *     启用指定输入法；要求该 IME 与无障碍服务同包——内置 Ime 满足。
 * - SoftKeyboardController.switchToInputMethod(imeId)
 *     把当前输入法切成指定 IME，不需要用户手动点选择器。
 *
 * 用完调用 restore() 切回原来的输入法，不改变用户默认输入法习惯。
 * API < 28 的设备不支持这套 API，isSupported() 返回 false，调用方回退到系统粘贴。
 */
public final class ImeCtl {
    private static final String TAG = "WXTEST";
    private static final String KEY_BEFORE = "ime_before";

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("imectl", Context.MODE_PRIVATE);
    }

    /**
     * 内置输入法的 imeId。系统标准格式是「包名/相对类名」，例如 com.x/.Ime，
     * 而不是「包名/全限定类名」。写成全限定类名会导致 ime list 认不出、ime enable 报
     * Unknown input method。这里取相对类名（去掉包名前缀那个点保留）。
     */
    private static String ourImeId(Context c) {
        String pkg = c.getPackageName();
        String cls = Ime.class.getName();
        String rel = cls.startsWith(pkg + ".") ? cls.substring(pkg.length()) : cls;
        return pkg + "/" + rel;
    }

    /** API 28+ 才有无障碍切换输入法的 SoftKeyboardController。 */
    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 28;
    }

    /**
     * 反射调用 SoftKeyboardController 的方法。
     * 原因：编译期 android.jar 里 setInputMethodEnabled 声明返回 int，
     * 而真机 framework 实际返回 boolean，直接调用会抛 NoSuchMethodError。
     * 反射按「方法名 + 参数类型」匹配，与返回类型无关，规避该差异。
     */
    private static Object call(Object sk, String name, Class<?>[] types, Object... args) {
        try {
            // 真机（尤其国产 ROM）里这些是 @hide 方法，签名与编译期 android.jar 不一致，
            // getMethod 精确匹配会失败。改为遍历所有方法（含隐藏），按「方法名 + 参数个数」匹配。
            java.lang.reflect.Method[] ms =
                    AccessibilityService.SoftKeyboardController.class.getDeclaredMethods();
            for (java.lang.reflect.Method m : ms) {
                if (!m.getName().equals(name)) continue;
                if (m.getParameterTypes().length != types.length) continue;
                m.setAccessible(true);
                return m.invoke(sk, args);
            }
            StringBuilder sig = new StringBuilder();
            for (java.lang.reflect.Method m : ms) sig.append(m.getName()).append(" ");
            Log.e(TAG, "反射 " + name + " 未找到，真机方法列表：" + sig);
            return null;
        } catch (Throwable e) {
            Log.e(TAG, "反射 " + name + " 失败：" + e);
            return null;
        }
    }

    /** 读取当前默认输入法的 imeId（读取无需任何权限）。 */
    public static String currentImeId(Context c) {
        try {
            return Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
        } catch (Throwable e) {
            Log.e(TAG, "读取当前输入法失败：" + e);
            return null;
        }
    }

    /**
     * 静默切到内置输入法。返回是否成功。
     * 成功时把切换前的输入法 id 记下来，供 restore() 切回。
     */
    public static boolean switchToOurs(AccessibilityService svc) {
        if (!isSupported()) {
            Log.e(TAG, "IME 切换不支持：API " + Build.VERSION.SDK_INT + " < 28");
            return false;
        }
        try {
            AccessibilityService.SoftKeyboardController sk = svc.getSoftKeyboardController();
            if (sk == null) {
                Log.e(TAG, "IME 切换失败：拿不到 SoftKeyboardController");
                return false;
            }
            String id = ourImeId(svc);
            String before = currentImeId(svc);
            if (before != null && !before.equals(id)) {
                // 记录原输入法：只在真正发生切换时记，避免把"我们自己"记成原输入法。
                sp(svc).edit().putString(KEY_BEFORE, before).apply();
            }
            Object enabled = call(sk, "setInputMethodEnabled",
                    new Class<?>[]{String.class, boolean.class}, id, true);
            Log.e(TAG, "IME enable 状态=" + enabled + " id=" + id);
            Object ok = call(sk, "switchToInputMethod",
                    new Class<?>[]{String.class}, id);
            boolean ret = Boolean.TRUE.equals(ok);
            Log.e(TAG, "IME 切到内置=" + ret + " 原值=" + ok);
            return ret;
        } catch (Throwable e) {
            Log.e(TAG, "IME 切换异常：" + e);
            return false;
        }
    }

    /** 切回切换前的输入法；没有记录则不动作。 */
    public static void restore(AccessibilityService svc) {
        if (!isSupported()) return;
        try {
            String before = sp(svc).getString(KEY_BEFORE, "");
            if (before == null || before.isEmpty()) return;
            AccessibilityService.SoftKeyboardController sk = svc.getSoftKeyboardController();
            if (sk == null) return;
            Object ok = call(sk, "switchToInputMethod",
                    new Class<?>[]{String.class}, before);
            Log.e(TAG, "IME 切回原输入法=" + ok + " -> " + before);
            sp(svc).edit().putString(KEY_BEFORE, "").apply();
        } catch (Throwable e) {
            Log.e(TAG, "IME 切回异常：" + e);
        }
    }

    /** 内置输入法是否已经启用（用于首次引导判断是否要用户手动启用）。 */
    public static boolean isOursEnabled(Context c) {
        try {
            String enabled = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_INPUT_METHODS);
            return enabled != null && enabled.contains(ourImeId(c));
        } catch (Throwable e) {
            return false;
        }
    }
}
