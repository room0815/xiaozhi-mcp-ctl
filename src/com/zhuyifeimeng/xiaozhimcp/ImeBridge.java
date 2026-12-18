package com.zhuyifeimeng.xiaozhimcp;

/**
 * 无障碍服务（Wx）与内置输入法（Ime）之间的通信桥。
 * 两者同进程运行，用静态字段传递"待输入文字"即可，无需跨进程 IPC。
 *
 * 流程：Wx 切换输入法前把正文 setPending()；Ime.onStartInputView 时
 * takePending() 取出并用 InputConnection.commitText 直接写入微信输入框，
 * 绕开微信屏蔽的无障碍节点树与部分手机失效的系统粘贴菜单。
 */
public final class ImeBridge {
    private static volatile String pending = null;
    private static volatile long pendingAt = 0L;

    /**
     * 内置输入法的实例引用。AccessibilityService 与 InputMethodService 跑在同一进程，
     * 所以可以持有它，在文字就位时主动触发一次 commitText —— 不必再靠「点输入框 →
     * onStartInputView」这一次性时机。这样搜索框写完可以直接点结果、不收键盘。
     */
    private static volatile Ime imeRef = null;

    /** 超过这个时间还没被输入法取走，就作废，避免旧文字在下次误写入。 */
    private static final long MAX_AGE_MS = 15000L;

    private ImeBridge() {}

    public static void register(Ime ime) { imeRef = ime; }

    public static void unregister(Ime ime) { if (imeRef == ime) imeRef = null; }

    /** 是否还有待写入文字（供调用方判断成功/失败，决定要不要切回输入法）。 */
    public static boolean hasPending() {
        String s = pending;
        return s != null && !s.isEmpty() && System.currentTimeMillis() - pendingAt <= MAX_AGE_MS;
    }

    /**
     * 主动触发一次写入。输入法已显示且输入框有焦点时，InputConnection 有效，能立刻 commit；
     * 否则 Ime.commitPending 会把文字放回队列，返回 false，等 onStartInputView 再写。
     */
    public static boolean commitNow() {
        Ime ime = imeRef;
        if (ime == null) return false;
        try { return ime.commitPending(); } catch (Throwable e) { return false; }
    }

    public static void setPending(String s) {
        pending = s;
        pendingAt = System.currentTimeMillis();
    }

    /** 取走待输入文字；过期或没有则返回 null，并清空防止重复写入。 */
    public static String takePending() {
        String s = pending;
        pending = null;
        if (s == null) return null;
        if (System.currentTimeMillis() - pendingAt > MAX_AGE_MS) return null;
        return s;
    }

    public static void clear() {
        pending = null;
        pendingAt = 0L;
    }
}
