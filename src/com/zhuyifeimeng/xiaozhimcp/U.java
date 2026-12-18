package com.zhuyifeimeng.xiaozhimcp;

import android.animation.ObjectAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 轻量视图工具：统一间距、圆角、字号与按压反馈。 */
public class U {

    public static final int BG       = 0xFF0A0F1A;
    public static final int CARD     = 0xFF141C2E;
    public static final int CARD2    = 0xFF1B2437;
    public static final int LINE     = 0xFF232C40;
    public static final int TXT      = 0xFFFFFFFF;
    public static final int SUB      = 0xFFA3AEC4;
    public static final int DIM      = 0xFF6B778E;
    public static final int BRAND    = 0xFF2F7BFF;
    public static final int BRAND2   = 0xFF6E5BFF;
    public static final int OK       = 0xFF35D07F;
    public static final int WARN     = 0xFFFFB020;
    public static final int BAD      = 0xFFFF4D5E;

    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static GradientDrawable bg(int color, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable stroke(int fill, int line, float radiusDp, int lineDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        d.setStroke(dp(c, lineDp), line);
        return d;
    }

    public static GradientDrawable grad(int c1, int c2, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{c1, c2});
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    /** 卡片/按钮统一按压反馈 */
    public static void press(View v, float radiusDp, boolean haptic) {
        Context c = v.getContext();
        GradientDrawable mask = bg(Color.WHITE, radiusDp, c);
        RippleDrawable rd = new RippleDrawable(ColorStateList.valueOf(0x3DFFFFFF), null, mask);
        v.setBackground(rd);
        if (haptic) {
            v.setOnTouchListener((view, e) -> {
                if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                return false;
            });
        }
    }

    public static TextView tv(Context c, String text, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(dp(c, 4), 1f);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    public static LinearLayout col(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lpW(float weight, int h) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, h);
        p.weight = weight;
        return p;
    }

    /** 竖直布局里按权重占满剩余高度（高度必须为 0） */
    public static LinearLayout.LayoutParams lpV(float weight, int w) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, 0);
        p.weight = weight;
        return p;
    }

    public static void pad(View v, int l, int t, int r, int b) {
        v.setPadding(dp(v.getContext(), l), dp(v.getContext(), t), dp(v.getContext(), r), dp(v.getContext(), b));
    }

    public static void margin(View v, int l, int t, int r, int b) {
        ViewGroup.LayoutParams raw = v.getLayoutParams();
        if (!(raw instanceof ViewGroup.MarginLayoutParams)) {
            raw = new ViewGroup.MarginLayoutParams(raw);
        }
        ViewGroup.MarginLayoutParams p = (ViewGroup.MarginLayoutParams) raw;
        Context c = v.getContext();
        p.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        v.setLayoutParams(p);
    }

    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(lp(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 0.6f))));
        return v;
    }

    public static View dot(Context c, int color, float dp) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        v.setLayoutParams(lp(U.dp(c, dp), U.dp(c, dp)));
        return v;
    }

    public static void fadeIn(View v) {
        v.setAlpha(0f);
        v.setTranslationY(dp(v.getContext(), 12));
        v.animate().alpha(1f).translationY(0f).setDuration(220).start();
    }

    public static void tap(View v) {
        ObjectAnimator a = ObjectAnimator.ofFloat(v, "alpha", 1f, 0.55f, 1f);
        a.setDuration(180);
        a.start();
    }

    public static int statusBarColor() {
        return Build.VERSION.SDK_INT >= 21 ? BG : Color.BLACK;
    }
}
