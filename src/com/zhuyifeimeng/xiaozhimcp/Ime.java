package com.zhuyifeimeng.xiaozhimcp;

import android.inputmethodservice.InputMethodService;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;
import android.util.TypedValue;
import android.graphics.Color;
import android.view.Gravity;

/**
 * 内置输入法：不发任何按键，只做一件事——把 ImeBridge 里的待发送文字
 * 用 commitText 直接写进当前获得焦点的输入框（微信聊天输入框 / 搜索框）。
 *
 * 为什么需要它：真机证实微信把整个页面的无障碍节点树屏蔽了，ACTION_SET_TEXT
 * 拿不到输入框；部分手机的系统粘贴菜单又失效。commitText 走的是输入法与输入框
 * 之间的 InputConnection 通道，不依赖节点树、也不依赖系统粘贴菜单，跨机型可靠。
 *
 * 它不会成为用户默认输入法：Wx 发消息时静默切过来，用完立刻切回原输入法。
 * 键盘视图做成一个极简的"小智输入中"提示条，避免遮挡聊天内容。
 *
 * 改造（不收键盘、直接点结果）：
 * - onCreate/onDestroy 把实例登记到 ImeBridge，Wx 可在文字就位时主动调 commitNow()，
 *   不再只等 onStartInputView 这一次性时机。
 * - 视图只是一根 96dp 的细提示条，不遮挡搜索结果/发送按钮，所以写完不用 hideKeyboard。
 */
public class Ime extends InputMethodService {

    @Override
    public void onCreate() {
        super.onCreate();
        ImeBridge.register(this);
    }

    @Override
    public void onDestroy() {
        ImeBridge.unregister(this);
        super.onDestroy();
    }

    @Override
    public View onCreateInputView() {
        TextView tv = new TextView(this);
        tv.setText("小智输入中 · 请勿操作");
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setBackgroundColor(0xFF2F7BFF);
        int h = (int) (getResources().getDisplayMetrics().density * 96);
        tv.setHeight(h);
        return tv;
    }

    /**
     * 输入框获得焦点、本输入法视图显示时触发——这是 commitText 的原生时机。
     * 必须等 onStartInputView（此时 InputConnection 已绑定），过早写入会丢。
     */
    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        commitPending();
    }

    /**
     * 供无障碍服务在切换后主动再触发一次，双保险。
     * @return 这次是否真的取到文字并尝试写入（ic 为空时把文字放回队列，返回 false）。
     */
    public boolean commitPending() {
        String text = ImeBridge.takePending();
        if (text == null || text.isEmpty()) return false;
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic == null) {
                // 时机不对，放回队列等 onStartInputView 再取。
                ImeBridge.setPending(text);
                return false;
            }
            ic.commitText(text, 1);
            android.util.Log.e("WXTEST", "IME commitText 已写入 " + text.length() + " 字");
            return true;
        } catch (Throwable e) {
            android.util.Log.e("WXTEST", "IME commitText 失败：" + e);
            return false;
        }
    }
}
