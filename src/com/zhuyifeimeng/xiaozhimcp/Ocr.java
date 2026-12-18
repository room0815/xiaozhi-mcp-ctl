package com.zhuyifeimeng.xiaozhimcp;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 本地离线 OCR：把当前屏幕截下来，用打包在 APK 里的 ML Kit 中文识别模型读成文字。
 *
 * 为什么要有它：有些界面（网页、小程序、游戏、图片里的字、自绘控件）无障碍拿不到文字，
 * 只靠节点树会「看不见」。这里全部在本机算，不联网、不上传截图。
 * 顺便还能按关键词在屏幕上找到某个字并点它，给小智当「眼睛 + 手指」。
 */
public final class Ocr {

    private static TextRecognizer recognizer;

    /** 最近一次 scan() 的截图尺寸，调用方按它换算比例坐标。 */
    public static int lastW, lastH;

    /**
     * 截图 + 识别一次要 0.5~0.8 秒，而调用方经常在同一个屏上连着问好几遍
     * （比如先看有没有「按住」再看有没有「发送」）。这里留一个很短的缓存：
     * 200 毫秒内重复问，直接给上次的结果；只要点过屏幕（invalidate）就作废。
     */
    private static List<L> cache;
    private static long cacheAt;
    private static boolean cacheOk;
    private static final long CACHE_MS = 900;

    private Ocr() {}

    /** 一行识别结果：文字 + 屏幕坐标框。 */
    public static final class L {
        public final String text;
        public final Rect box;

        L(String t, Rect b) {
            text = t;
            box = b;
        }
    }

    /**
     * 截一张图，把整屏文字连坐标一起返回。
     * 微信这类界面无障碍读不到节点，只能靠它当眼睛。失败返回空表。
     * 必须在后台线程调用（内部会等识别结果）。
     */
    public static List<L> scan() {
        return scan(false);
    }

    /** 点过屏幕以后调用：丢掉缓存，下一轮必须重新截图。 */
    public static void invalidate() {
        cacheOk = false;
    }

    /**
     * @param force true 时无视缓存，一定重新截一张
     */
    public static List<L> scan(boolean force) {
        long now = android.os.SystemClock.uptimeMillis();
        if (!force && cacheOk && cache != null && now - cacheAt < CACHE_MS) return cache;
        List<L> out = new ArrayList<>();
        Wx svc = Wx.instance();
        if (svc == null || Build.VERSION.SDK_INT < 30) return out;
        Bitmap full = shot(svc);
        if (full == null) return out;
        int ow = full.getWidth(), oh = full.getHeight();
        // 提速：原图 1080×2244 识别一轮要 0.6~1 秒，缩到一半再识别快 2~3 倍；
        // 识别框按比例放大回原尺寸，调用方拿到的还是屏幕真实坐标。
        float sc = ow > 900 ? 0.5f : 1f;
        Bitmap use = full;
        if (sc != 1f) {
            try {
                use = Bitmap.createScaledBitmap(full, Math.max(1, Math.round(ow * sc)),
                        Math.max(1, Math.round(oh * sc)), true);
            } catch (Throwable e) {
                use = full;
                sc = 1f;
            }
            if (use == null) { use = full; sc = 1f; }
        }
        try {
            Text text = Tasks.await(recognizer().process(InputImage.fromBitmap(use, 0)),
                    8, TimeUnit.SECONDS);
            lastW = ow;
            lastH = oh;
            for (Text.TextBlock b : text.getTextBlocks()) {
                for (Text.Line l : b.getLines()) {
                    Rect r0 = l.getBoundingBox();
                    if (r0 == null || r0.width() <= 0 || r0.height() <= 0) continue;
                    String s = l.getText().trim();
                    if (s.isEmpty()) continue;
                    Rect r = sc == 1f ? r0
                            : new Rect(Math.round(r0.left / sc), Math.round(r0.top / sc),
                                    Math.round(r0.right / sc), Math.round(r0.bottom / sc));
                    out.add(new L(s, r));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (use != full) {
                try { use.recycle(); } catch (Throwable ignored) {}
            }
            try { full.recycle(); } catch (Throwable ignored) {}
        }
        cache = out;
        cacheAt = android.os.SystemClock.uptimeMillis();
        cacheOk = true;
        return out;
    }

    /** 无障碍服务在，才有资格截屏。 */
    public static boolean available() {
        return Wx.instance() != null;
    }

    public static String engine() {
        return "ML Kit 中文识别（模型已打包在应用内，离线运行）";
    }

    private static synchronized TextRecognizer recognizer() {
        if (recognizer == null) {
            recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
        }
        return recognizer;
    }

    /**
     * 读当前屏幕。
     * @param keyword 只想找某个词时填，空着就返回整屏文字
     * @param tap     找到关键词后要不要直接点它
     */
    public static String read(Context c, String keyword, boolean tap) {
        Wx svc = Wx.instance();
        if (svc == null) {
            return "屏幕识别没做成：无障碍服务没开。请让用户到「小智MCP控制台」→ 设置 → 权限设置 → 无障碍服务，"
                    + "打开「小智控制台·微信自动操作」以后再说一次。";
        }
        String kw = keyword == null ? "" : keyword.trim();
        Bitmap bmp = null;
        boolean newSys = Build.VERSION.SDK_INT >= 30;
        if (newSys) bmp = shot(svc);
        if (bmp == null) {
            // 安卓 10 及以下截不到图；30 以上截不到，说明系统或当前界面不让截（比如支付界面）。
            if (!newSys) return fromNodes(svc, kw, tap);
            return "这次没截到图（系统或当前界面不允许截屏，比如支付、密码这类页面）。"
                    + "可以让用户换一个界面再试；读屏能读到的文字我仍然能看。";
        }
        try {
            Text text = Tasks.await(recognizer().process(InputImage.fromBitmap(bmp, 0)),
                    25, TimeUnit.SECONDS);
            return format(text, kw, tap, svc, bmp.getWidth(), bmp.getHeight());
        } catch (Throwable e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            return "屏幕识别失败：" + m + "。可以让用户再试一次，或者换一个界面。";
        } finally {
            try { bmp.recycle(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 只要坐标：截图识别，返回包含该关键词的那一行的位置；找不到返回 null。
     * 给「微信搜到的联系人在节点树里读不出来」这种情况兜底用的。
     * 注意：会阻塞（最多几秒），必须在后台线程调用。
     */
    public static Rect find(String kw) {
        Wx svc = Wx.instance();
        if (svc == null || TextUtils.isEmpty(kw)) return null;
        if (Build.VERSION.SDK_INT < 30) return null;
        Bitmap bmp = shot(svc);
        if (bmp == null) return null;
        try {
            Text text = Tasks.await(recognizer().process(InputImage.fromBitmap(bmp, 0)),
                    12, TimeUnit.SECONDS);
            String k = kw.replace(" ", "").replace("\u00a0", "").trim();
            if (k.isEmpty()) return null;
            Rect best = null;
            int bestLen = Integer.MAX_VALUE;
            for (Text.TextBlock b : text.getTextBlocks()) {
                for (Text.Line l : b.getLines()) {
                    String s = l.getText().replace(" ", "").replace("\u00a0", "").trim();
                    if (s.isEmpty() || !s.contains(k)) continue;
                    if (s.length() < bestLen) {
                        bestLen = s.length();
                        best = l.getBoundingBox();
                    }
                }
            }
            return best;
        } catch (Throwable e) {
            return null;
        } finally {
            try { bmp.recycle(); } catch (Throwable ignored) {}
        }
    }

    // ============================ 精准点击 ============================

    private static final class Click {
        final AccessibilityNodeInfo node;
        final String text;
        final int score;
        Click(AccessibilityNodeInfo n, String t, int s) { node = n; text = t; score = s; }
    }

    /**
     * 精准点击：按文字点时优先点无障碍节点本身（最准），读不到节点才用 OCR 文字框；
     * 也可以直接按相对坐标点。只读不点用 action=find。
     */
    public static String precise(Context c, JSONObject a) {
        Wx svc = Wx.instance();
        if (svc == null)
            return "精准点击没做成：无障碍服务没开。请到「小智MCP控制台」→ 设置 → 权限设置 → 无障碍服务，打开后说一次。";
        String action = a.optString("action", "text");
        int index = Math.max(0, a.optInt("index", 0));
        int dx = a.optInt("dx", 0), dy = a.optInt("dy", 0);

        if ("point".equals(action)) {
            int x = a.optInt("x", -1), y = a.optInt("y", -1);
            if (x < 0 || y < 0 || x > 1000 || y > 1000)
                return "坐标要给 0~1000 的两个数：左上角 0,0，右下角 1000,1000。";
            int px = Math.round(x * svc.getResources().getDisplayMetrics().widthPixels / 1000f);
            int py = Math.round(y * svc.getResources().getDisplayMetrics().heightPixels / 1000f);
            boolean ok = Wx.tapPoint(px, py);
            return "按坐标点" + (ok ? "了" : "失败") + "：相对位置 " + x + "," + y
                    + "，实际像素 " + px + "," + py + "。";
        }

        String kw = a.optString("keyword", "").trim();
        if (kw.isEmpty()) return "按文字点要说清点哪个字，比如 keyword 填「确定」。";
        String k = normKw(kw);
        if (k.isEmpty()) return "这个关键词里没有能认的字，换一个词试试。";

        // 1) 无障碍节点：能拿到按钮本身就是最准的，直接点按钮，不用猜坐标。
        List<Click> hits = nodeHits(svc, k);
        if (!hits.isEmpty()) {
            int at = Math.min(index, hits.size() - 1);
            Click hit = hits.get(at);
            Rect box = boundsOf(hit.node);
            String pos = box == null ? "" : "，中心 " + box.centerX() + "," + box.centerY();
            String more = hits.size() > 1 ? "（同屏找到 " + hits.size() + " 个，点的是第 " + (at + 1) + " 个）" : "";
            if ("find".equals(action))
                return "找到按钮「" + hit.text + "」" + pos + more + "。";
            boolean ok;
            if ((dx != 0 || dy != 0) && box != null)
                ok = Wx.tapPoint(box.centerX() + dx, box.centerY() + dy);
            else
                ok = Wx.tapNodePublic(hit.node);
            return "按界面按钮「" + hit.text + "」" + (ok ? "点好了" : "没点上") + pos + more + "。";
        }

        // 2) 节点拿不到（网页、小程序、自绘控件），退回 OCR 文字框。
        List<L> lines = scan(true);
        if (lines.isEmpty())
            return "这一屏既没有可点的按钮，也没识别到文字。可以换一屏，或者用 action=point 按坐标点。";
        List<L> matched = new ArrayList<>();
        for (L l : lines) if (normKw(l.text).contains(k)) matched.add(l);
        if (matched.isEmpty())
            return "屏幕上没找到「" + kw + "」。这一屏读到的是：" + brief(lines);
        L hit = matched.get(Math.min(index, matched.size() - 1));
        int px = hit.box.centerX() + dx, py = hit.box.centerY() + dy;
        String pos = "文字框中心 " + px + "," + py
                + (matched.size() > 1 ? "（同屏 " + matched.size() + " 处，取第 " + (Math.min(index, matched.size() - 1) + 1) + " 处）" : "");
        if ("find".equals(action)) return "找到「" + hit.text.trim() + "」，位置在" + pos + "。";
        boolean ok = Wx.tapPoint(px, py);
        return "按屏幕上的字「" + hit.text.trim() + "」" + (ok ? "点好了" : "没点上") + "，" + pos + "。";
    }

    private static String normKw(String s) {
        if (s == null) return "";
        return s.replace(" ", "").replace("\u00a0", "")
                .replaceAll("[,，。!！?？:：、;；\"'`()（）\\[\\]{}【】<>·—\\-]", "")
                .toLowerCase(Locale.CHINA);
    }

    private static Rect boundsOf(AccessibilityNodeInfo n) {
        try {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            return r.width() > 0 && r.height() > 0 ? r : null;
        } catch (Throwable e) {
            return null;
        }
    }

    private static List<Click> nodeHits(Wx svc, String k) {
        List<Click> out = new ArrayList<>();
        AccessibilityNodeInfo root = null;
        try { root = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
        if (root == null) return out;
        collectHits(root, k, out, 0);
        Collections.sort(out, (x, y) -> Integer.compare(y.score, x.score));
        return out;
    }

    private static void collectHits(AccessibilityNodeInfo n, String k, List<Click> out, int depth) {
        if (n == null || depth > 35 || out.size() > 100) return;
        try {
            CharSequence cs = n.getText();
            String text = cs == null ? "" : cs.toString().trim();
            if (TextUtils.isEmpty(text)) {
                cs = n.getContentDescription();
                text = cs == null ? "" : cs.toString().trim();
            }
            if (!TextUtils.isEmpty(text) && n.isVisibleToUser()) {
                String norm = normKw(text);
                int score = norm.equals(k) ? 100 : norm.startsWith(k) ? 85 : norm.contains(k) ? 65 : 0;
                if (score > 0) {
                    boolean clickable = n.isClickable();
                    if (!clickable) {
                        AccessibilityNodeInfo p = n.getParent();
                        for (int i = 0; p != null && i < 5; i++) {
                            try {
                                if (p.isClickable()) { clickable = true; break; }
                                p = p.getParent();
                            } catch (Throwable t) { break; }
                        }
                    }
                    out.add(new Click(n, text, score + (clickable ? 20 : 0)));
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) collectHits(n.getChild(i), k, out, depth + 1);
        } catch (Throwable ignored) {}
    }

    private static String brief(List<L> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size() && i < 12; i++) sb.append("\n").append(lines.get(i).text.trim());
        return sb.toString();
    }

    // ============================ 截图 ============================

    private static Bitmap shot(final Wx svc) {
        final CountDownLatch latch = new CountDownLatch(1);
        final Bitmap[] out = new Bitmap[1];
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, new Handler(Looper.getMainLooper())::post,
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(AccessibilityService.ScreenshotResult r) {
                            HardwareBuffer hb = null;
                            try {
                                hb = r.getHardwareBuffer();
                                Bitmap b = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                                if (b != null) out[0] = b.copy(Bitmap.Config.ARGB_8888, false);
                            } catch (Throwable ignored) {
                            } finally {
                                try { if (hb != null) hb.close(); } catch (Throwable ignored) {}
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            latch.countDown();
                        }
                    });
            latch.await(4, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
        return out[0];
    }

    // ============================ 结果整理 ============================

    private static String format(Text text, String kw, boolean tap, Wx svc, int W, int H) {
        List<Text.Line> lines = new ArrayList<>();
        for (Text.TextBlock b : text.getTextBlocks()) {
            for (Text.Line l : b.getLines()) {
                String s = l.getText().trim();
                if (!s.isEmpty()) lines.add(l);
            }
        }
        if (lines.isEmpty()) {
            return "当前屏幕上没识别到文字。可能是纯图片、全黑，或者这一屏本来就没字。";
        }

        if (TextUtils.isEmpty(kw)) {
            StringBuilder sb = new StringBuilder("当前屏幕识别到 ").append(lines.size()).append(" 行文字：\n");
            int i = 0;
            for (Text.Line l : lines) {
                if (i >= 40) {
                    sb.append("……后面还有 ").append(lines.size() - 40).append(" 行，没全念。");
                    break;
                }
                sb.append(++i).append("、").append(l.getText().trim()).append("\n");
            }
            sb.append("（本地离线识别，截图没有离开这台手机。）");
            return sb.toString().trim();
        }

        Text.Line hit = null;
        for (Text.Line l : lines) {
            if (l.getText().contains(kw)) { hit = l; break; }
        }
        if (hit == null) {
            StringBuilder sb = new StringBuilder("屏幕上没找到「" + kw + "」。这一屏能读到的文字是：");
            int i = 0;
            for (Text.Line l : lines) {
                if (i++ >= 12) break;
                sb.append("\n").append(l.getText().trim());
            }
            return sb.toString();
        }

        Rect r = hit.getBoundingBox();
        String where = where(r, W, H);
        String base = "在屏幕上找到「" + hit.getText().trim() + "」，位置在" + where + "。";
        if (!tap) return base + "需要点它的话，把 tap 设成 true 再说一次。";
        boolean ok = tapAt(svc, r.centerX(), r.centerY());
        return base + (ok ? "已经点了它。" : "但它没点上（可能被弹窗挡住或者不可点）。");
    }

    private static String where(Rect r, int W, int H) {
        if (W <= 0 || H <= 0) return "屏幕上";
        float x = r.centerX() / (float) W, y = r.centerY() / (float) H;
        String v = y < 0.28f ? "偏上" : y < 0.72f ? "中间" : "偏下";
        String h = x < 0.3f ? "靠左" : x < 0.7f ? "居中" : "靠右";
        return "屏幕" + v + "、" + h;
    }

    private static boolean tapAt(Wx svc, int x, int y) {
        try {
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 60))
                    .build();
            return svc.dispatchGesture(gd, null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 老系统（安卓 10 及以下）截不了图，只能读无障碍节点上的文字，尽量别丢功能。 */
    private static String fromNodes(Wx svc, String kw, boolean tap) {
        AccessibilityNodeInfo root = null;
        try {
            root = svc.getRootInActiveWindow();
        } catch (Throwable ignored) {}
        if (root == null) return "读不到当前界面（无障碍没拿到窗口）。请让用户切到要看的界面再说一次。";
        List<String> out = new ArrayList<>();
        collectText(root, out, 0);
        if (out.isEmpty()) return "当前界面没有可读的文字（这个系统版本也截不了图，升级到安卓 11 以上就能用截图识别）。";
        if (TextUtils.isEmpty(kw)) {
            StringBuilder sb = new StringBuilder("当前界面读到 ").append(out.size()).append(" 行文字：\n");
            int i = 0;
            for (String s : out) {
                if (i >= 40) break;
                sb.append(++i).append("、").append(s).append("\n");
            }
            sb.append("（这台手机系统较老，用的是界面文字，不是截图识别。）");
            return sb.toString().trim();
        }
        for (String s : out) if (s.contains(kw)) return "当前界面上有「" + kw + "」：" + s + "（老系统不能按坐标点它）。";
        return "当前界面上没找到「" + kw + "」。";
    }

    private static void collectText(AccessibilityNodeInfo n, List<String> out, int depth) {
        if (n == null || depth > 30 || out.size() > 120) return;
        try {
            CharSequence t = n.getText();
            if (t != null) {
                String s = t.toString().trim();
                if (!s.isEmpty() && n.isVisibleToUser()) out.add(s);
            }
            for (int i = 0; i < n.getChildCount(); i++) collectText(n.getChild(i), out, depth + 1);
        } catch (Throwable ignored) {}
    }
}
