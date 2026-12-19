package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.provider.MediaStore;
import android.text.TextUtils;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用户体验改进计划 / 意见反馈
 *
 * 设计原则（与用户协议一致）：
 *  - 默认关闭；只有用户主动打开开关才生效
 *  - 用户提交反馈时可见「将发送哪些内容」，可逐项勾选
 *  - 本地双层脱敏：文字正则脱敏 + 图片 OCR 识别后涂抹敏感区
 *  - 传输加密（HTTPS），服务端再做二次脱敏与加密存储
 *  - 异常自动上报仅收集崩溃堆栈/错误日志，不含短信/通话/微信内容
 */
public class Feedback {

    /** 服务端反馈接口（与 OTA 同域，走同一网关） */
    private static String endpoint(Context c) {
        return Ota.base(c) + "/api/feedback";
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("mcp", Context.MODE_PRIVATE);
    }

    /** 体验改进计划开关（默认关闭） */
    public static boolean enabled(Context c) {
        return sp(c).getBoolean("ux_enabled", false);
    }

    public static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("ux_enabled", on).apply();
    }

    // ==================== 本地文字脱敏 ====================

    private static final Pattern[] SENSITIVE = {
            // MCP 接入点
            Pattern.compile("wss?://[^\\s'\"<>，。；]+", Pattern.CASE_INSENSITIVE),
            // token / key 凭据
            Pattern.compile("\\b(?:token|key|secret|access_token|api_?key|password|passwd|pwd)\\s*=\\s*[A-Za-z0-9._~+/-]{4,}", Pattern.CASE_INSENSITIVE),
            Pattern.compile("Bearer\\s+[A-Za-z0-9._~+/-]+", Pattern.CASE_INSENSITIVE),
            // 手机号
            Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)"),
            // 身份证
            Pattern.compile("(?<!\\d)([1-9]\\d{5})\\d{8}(\\d{3}[\\dXx])(?!\\d)"),
            // 银行卡
            Pattern.compile("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)"),
            // 邮箱
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
            // IP
            Pattern.compile("(?<!\\d)(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?!\\d)"),
            // 微信号 / QQ
            Pattern.compile("(微信号|微信|wx|wechat|QQ|qq号)\\s*[:：]\\s*[A-Za-z0-9_-]{5,20}", Pattern.CASE_INSENSITIVE)
    };

    public static String redact(String input) {
        if (input == null) return "";
        String s = input;
        s = s.replaceAll("wss?://[^\\s'\"<>，。；]+", "[已脱敏:接入点]");
        s = s.replaceAll("(?i)\\b(?:token|key|secret|access_token|api_?key|password|passwd|pwd)\\s*=\\s*[A-Za-z0-9._~+/-]{4,}", "[已脱敏]");
        s = s.replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/-]+", "Bearer [已脱敏]");
        s = s.replaceAll("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)", "$1****$2");
        s = s.replaceAll("(?<!\\d)([1-9]\\d{5})\\d{8}(\\d{3}[\\dXx])(?!\\d)", "$1********$2");
        s = s.replaceAll("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)", "$1********$2");
        s = s.replaceAll("([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\\.[A-Za-z]{2,})", "$1@[已脱敏]");
        s = s.replaceAll("(?<!\\d)(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}(?!\\d)", "$1.$2.*.*");
        s = s.replaceAll("(?i)(微信号|微信|wx|wechat|QQ|qq号)\\s*[:：]\\s*[A-Za-z0-9_-]{5,20}", "$1: [已脱敏]");
        return s;
    }

    /** 统计命中敏感项数量（用于提示用户） */
    public static int hitCount(String input) {
        if (TextUtils.isEmpty(input)) return 0;
        int n = 0;
        for (Pattern p : SENSITIVE) {
            Matcher m = p.matcher(input);
            while (m.find()) n++;
        }
        return n;
    }

    // ==================== 图片本地 OCR 涂抹脱敏 ====================

    /**
     * 对图片做本地 OCR，识别出的文字区域涂黑脱敏，返回脱敏后的 JPEG 字节。
     * 全程在设备本地完成，原图不上传。
     */
    public static void redactImage(Context c, Bitmap bitmap, final ImageCb cb) {
        try {
            InputImage image = InputImage.fromBitmap(bitmap, 0);
            TextRecognizer recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
            recognizer.process(image)
                    .addOnSuccessListener(visionText -> {
                        Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, true);
                        Canvas canvas = new Canvas(copy);
                        Paint paint = new Paint();
                        paint.setColor(Color.BLACK);
                        paint.setStyle(Paint.Style.FILL);
                        // 涂抹所有识别到的文字块（保守做法：宁可多涂）
                        for (Text.TextBlock block : visionText.getTextBlocks()) {
                            android.graphics.Rect r = block.getBoundingBox();
                            if (r != null) canvas.drawRect(r, paint);
                        }
                        cb.done(toJpeg(copy), visionText.getTextBlocks().size());
                    })
                    .addOnFailureListener(e -> {
                        // OCR 失败时采取保守策略：整张图涂黑，绝不上传未脱敏原图
                        Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, true);
                        Canvas canvas = new Canvas(copy);
                        canvas.drawColor(Color.BLACK);
                        cb.done(toJpeg(copy), -1);
                    });
        } catch (Throwable e) {
            cb.done(null, -1);
        }
    }

    public interface ImageCb {
        void done(byte[] jpeg, int blocksRedacted);
    }

    private static byte[] toJpeg(Bitmap b) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 80, bo);
            return bo.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 从 content:// Uri 读取 Bitmap */
    public static Bitmap loadBitmap(Context c, Uri uri) {
        try {
            return MediaStore.Images.Media.getBitmap(c.getContentResolver(), uri);
        } catch (IOException e) {
            return null;
        }
    }

    // ==================== 打包与上传 ====================

    /** 构造反馈 JSON（调用方负责先本地脱敏 text 与图片） */
    public static JSONObject build(Context c, String type, String text, JSONObject logs, JSONObject device, List<String> images) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", type);
            o.put("appVersion", Ota.name(c));
            o.put("appVersionCode", Ota.code(c));
            o.put("consent", enabled(c));
            o.put("text", redact(text));
            o.put("logs", logs != null ? logs : new JSONObject());
            o.put("device", device != null ? device : new JSONObject());
            o.put("notes", "");
            JSONArray arr = new JSONArray();
            if (images != null) for (String s : images) arr.put(s);
            o.put("images", arr);
        } catch (Throwable ignored) {}
        return o;
    }

    /** 提交反馈；cb 回调主线程无关，调用方自行切回 UI 线程 */
    public static void submit(Context c, JSONObject payload, final SubmitCb cb) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            HttpURLConnection con = null;
            try {
                URL u = new URL(endpoint(app));
                con = (HttpURLConnection) u.openConnection();
                con.setRequestMethod("POST");
                con.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                con.setConnectTimeout(12000);
                con.setReadTimeout(30000);
                con.setDoOutput(true);
                byte[] body = payload.toString().getBytes("UTF-8");
                try (OutputStream os = con.getOutputStream()) {
                    os.write(body);
                    os.flush();
                }
                int code = con.getResponseCode();
                if (code == 200) cb.done(true, "提交成功，感谢你的反馈");
                else cb.done(false, "提交失败（HTTP " + code + "）");
            } catch (Throwable e) {
                cb.done(false, "提交失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            } finally {
                if (con != null) con.disconnect();
            }
        }, "fb-submit").start();
    }

    public interface SubmitCb {
        void done(boolean ok, String msg);
    }

    /** 采集基础设备信息（不含任何个人数据） */
    public static JSONObject deviceInfo(Context c) {
        JSONObject o = new JSONObject();
        try {
            o.put("model", android.os.Build.MODEL);
            o.put("brand", android.os.Build.BRAND);
            o.put("android", android.os.Build.VERSION.RELEASE);
            o.put("sdk", android.os.Build.VERSION.SDK_INT);
        } catch (Throwable ignored) {}
        return o;
    }
}
