package com.zhuyifeimeng.xiaozhimcp;

import android.Manifest;
import android.app.ActivityManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.graphics.SurfaceTexture;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.label.ImageLabel;
import com.google.mlkit.vision.label.ImageLabeler;
import com.google.mlkit.vision.label.ImageLabeling;
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 拍照识别：小智说「拍张照看看」时，这台手机真的打开相机拍一张，
 * 照片只在本机离线识别（图像标签 + 图上文字），把「这是一张……的照片」
 * 这样的文字回给小智，原图不上传、不发送。
 *
 * 取景：默认在屏幕右上角开一个小悬浮窗当取景框，几秒后自动拍完就收起；
 * 关掉取景窗时用离屏预览，不打扰当前界面。后台拍照默认关，需要用户打开。
 */
public final class Photo {

    private Photo() {}

    /** 本次拍照想开取景窗但没权限，已在内部降级成离屏拍照，回话里补一句说明。 */
    private static volatile boolean floatDenied = false;

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("mcp", Context.MODE_PRIVATE);
    }

    // ==================== 开关 ====================

    /** 允许小智在应用退到后台时拍照；默认关，开了才不会误触。 */
    public static boolean bgAllowed(Context c) {
        return sp(c).getBoolean("photo_bg", false);
    }
    public static void setBgAllowed(Context c, boolean on) {
        sp(c).edit().putBoolean("photo_bg", on).apply();
    }

    /** 拍照时右上角显示取景悬浮窗；默认开。 */
    public static boolean floatOn(Context c) {
        return sp(c).getBoolean("photo_float", true);
    }
    public static void setFloatOn(Context c, boolean on) {
        sp(c).edit().putBoolean("photo_float", on).apply();
    }

    /** 当前摄像头：front 前置 / back 后置。 */
    public static String facing(Context c) {
        String f = sp(c).getString("photo_facing", "back");
        return TextUtils.isEmpty(f) ? "back" : f;
    }
    public static void setFacing(Context c, String f) {
        sp(c).edit().putString("photo_facing", "front".equals(f) ? "front" : "back").apply();
    }
    public static void switchFacing(Context c) {
        setFacing(c, "front".equals(facing(c)) ? "back" : "front");
    }

    /** 拍完是否存进手机相册；默认不存，小智带了 save=true 就存这一次。 */
    public static boolean keepAlbum(Context c) {
        return sp(c).getBoolean("photo_save", false);
    }
    public static void setKeepAlbum(Context c, boolean on) {
        sp(c).edit().putBoolean("photo_save", on).apply();
    }

    // ==================== 工具入口 ====================

    public static String control(Context c, JSONObject a) {
        String action = a.optString("action", "take");
        if ("switch".equals(action)) {
            switchFacing(c);
            return "已切换到" + ("front".equals(facing(c)) ? "前置" : "后置") + "摄像头。";
        }
        if ("status".equals(action)) {
            return "拍照设置：当前是" + ("front".equals(facing(c)) ? "前置" : "后置") + "摄像头，"
                    + "取景悬浮窗" + (floatOn(c) ? "开" : "关") + "，"
                    + "后台拍照" + (bgAllowed(c) ? "开" : "关") + "，"
                    + "保存相册" + (keepAlbum(c) ? "开" : "关") + "。";
        }
        String want = a.optString("facing", "");
        if (!TextUtils.isEmpty(want)) setFacing(c, want);
        boolean save = a.has("save") ? a.optBoolean("save") : keepAlbum(c);
        floatDenied = false;
        String r = take(c, save);
        if (floatDenied) r = "（没给悬浮窗权限，这次没开取景窗，改用离屏拍照，照片照样能认出来）\n" + r;
        return r;
    }

    private static boolean foreground(Context c) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps == null) return false;
            for (ActivityManager.RunningAppProcessInfo p : ps) {
                if (p.processName == null || !p.processName.equals(c.getPackageName())) continue;
                // 小智通过 MCP 调用时，本应用常处于「前台服务」状态而不是普通前台，
                // 只认 IMPORTANCE_FOREGROUND 会误判成后台，直接把拍照拒掉。
                if (p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        || p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
                    return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String take(final Context c, final boolean saveAlbum) {
        final Context app = c.getApplicationContext();
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            return "拍照需要相机权限。请到「小智MCP控制台」→ 权限设置 → 相机，把权限打开后再说一次。";
        if (!foreground(app) && !bgAllowed(app))
            return "应用现在在后台，你没开「允许后台拍照」。请打开「小智MCP控制台」→ 设置 → 拍照识别，"
                    + "把「允许后台拍照」打开，或者先打开应用再说一次。";
        // 没给悬浮窗权限不该让整个拍照失败：自动降级成离屏预览，只是用户看不到取景框。
        final boolean wantFloat = floatOn(app);
        final boolean showFloat = wantFloat && !(Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(app));
        floatDenied = wantFloat && !showFloat;

        final CountDownLatch done = new CountDownLatch(1);
        final String[] result = new String[1];
        result[0] = "拍照没能在规定时间内完成，可以再试一次。";
        cleanupHook = null;
        shoot(app, showFloat, saveAlbum, result, done);
        try {
            if (!done.await(35, TimeUnit.SECONDS)) {
                Runnable h = cleanupHook;
                if (h != null) h.run();
                return "拍照超时了，可以把取景窗关掉再试一次。";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Runnable h = cleanupHook;
            if (h != null) h.run();
            return "拍照被打断了，再说一次试试。";
        }
        return result[0] == null ? "拍照没有拿到照片，再说一次试试。" : result[0];
    }

    /** 超时或异常时用来收掉悬浮窗，避免留一个取景框在屏幕上。 */
    private static volatile Runnable cleanupHook;

    /**
     * 只有「往窗口加取景视图」这一步在主线程做；相机打开、等待、拍照全在后台线程，
     * 绝不能堵住主线程（否则小智那边会看到界面卡住）。
     */
    private static void shoot(final Context c, boolean showFloat, final boolean saveAlbum,
                              final String[] result, final CountDownLatch done) {
        new Thread(() -> {
            final Handler main = new Handler(Looper.getMainLooper());
            final TextureView[] tvRef = new TextureView[1];
            final WindowManager[] wmRef = new WindowManager[1];
            final SurfaceTexture[] stRef = new SurfaceTexture[1];
            final CountDownLatch surfaceReady = new CountDownLatch(1);
            try {
                if (showFloat) {
                    final CountDownLatch added = new CountDownLatch(1);
                    main.post(() -> {
                        try {
                            TextureView tv = new TextureView(c);
                            tv.setOpaque(false);
                            tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                                @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                                    stRef[0] = s;
                                    surfaceReady.countDown();
                                }
                                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
                                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
                                @Override public void onSurfaceTextureUpdated(SurfaceTexture s) {}
                            });
                            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
                            int type = Build.VERSION.SDK_INT >= 26
                                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                    : WindowManager.LayoutParams.TYPE_PHONE;
                            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                    U.dp(c, 176), U.dp(c, 224), type,
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                                    PixelFormat.TRANSLUCENT);
                            lp.gravity = Gravity.TOP | Gravity.END;
                            lp.x = -U.dp(c, 12);
                            lp.y = U.dp(c, 72);
                            wm.addView(tv, lp);
                            tvRef[0] = tv;
                            wmRef[0] = wm;
                        } catch (Throwable ignored) {}
                        added.countDown();
                    });
                    added.await(3, TimeUnit.SECONDS);
                    surfaceReady.await(3, TimeUnit.SECONDS);
                } else {
                    stRef[0] = new SurfaceTexture(0);
                }
                if (stRef[0] == null) {
                    result[0] = "取景窗没能打开，可以关掉取景悬浮窗再让我拍。";
                    cleanup(wmRef[0], tvRef[0]);
                    done.countDown();
                    return;
                }
                final Surface preview = new Surface(stRef[0]);
                cleanupHook = () -> {
                    try { preview.release(); } catch (Throwable ignored) {}
                    cleanup(wmRef[0], tvRef[0]);
                };
                runCamera(c, preview, saveAlbum, result, done, () -> {
                    try { preview.release(); } catch (Throwable ignored) {}
                    cleanup(wmRef[0], tvRef[0]);
                    cleanupHook = null;
                });
            } catch (Throwable e) {
                result[0] = "拍照失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                cleanup(wmRef[0], tvRef[0]);
                done.countDown();
            }
        }, "photo-shoot").start();
    }

    private interface Finish {
        void run();
    }

    private static void cleanup(WindowManager wm, TextureView tv) {
        try { if (wm != null && tv != null && tv.getParent() != null) wm.removeView(tv); }
        catch (Throwable ignored) {}
    }

    private static void runCamera(final Context c, final Surface preview, final boolean saveAlbum,
                                  final String[] result, final CountDownLatch done, final Finish finish) {
        CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        final Handler main = new Handler(Looper.getMainLooper());
        ImageReader reader = null;
        CameraDevice[] dev = new CameraDevice[1];
        CameraCaptureSession[] session = new CameraCaptureSession[1];
        // 拍完把相机让出来，不然手电筒、别的相机应用会用不了
        final Runnable closeAll = () -> {
            try { if (session[0] != null) session[0].close(); } catch (Throwable ignored) {}
            try { if (dev[0] != null) dev[0].close(); } catch (Throwable ignored) {}
            finish.run();
        };
        try {
            if (cm == null) throw new IllegalStateException("没有相机服务");
            String[] ids = cm.getCameraIdList();
            if (ids == null || ids.length == 0) throw new IllegalStateException("这台手机没有摄像头");
            boolean wantFront = "front".equals(facing(c));
            String id = null;
            int facingConst = wantFront ? CameraCharacteristics.LENS_FACING_FRONT
                    : CameraCharacteristics.LENS_FACING_BACK;
            for (String s : ids) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(s);
                Integer lens = ch.get(CameraCharacteristics.LENS_FACING);
                if (lens != null && lens == facingConst) { id = s; break; }
            }
            if (id == null) id = ids[0];
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            android.util.Size[] sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(android.graphics.ImageFormat.JPEG);
            android.util.Size sz = sizes != null && sizes.length > 0 ? sizes[0] : new android.util.Size(1280, 720);

            final ImageReader[] ref = new ImageReader[1];
            reader = ImageReader.newInstance(sz.getWidth(), sz.getHeight(),
                    android.graphics.ImageFormat.JPEG, 1);
            ref[0] = reader;
            final byte[][] jpeg = new byte[1][];
            reader.setOnImageAvailableListener(ir -> {
                Image image = null;
                try {
                    image = ir.acquireLatestImage();
                    if (image != null) {
                        Image.Plane p = image.getPlanes()[0];
                        java.nio.ByteBuffer buf = p.getBuffer();
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        jpeg[0] = data;
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { if (image != null) image.close(); } catch (Throwable ignored) {}
                    new Thread(() -> {
                        String txt = describe(c, jpeg[0], saveAlbum);
                        result[0] = txt;
                        closeAll.run();
                        done.countDown();
                    }, "photo-recognize").start();
                }
            }, main);

            final CountDownLatch opened = new CountDownLatch(1);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) { dev[0] = d; opened.countDown(); }
                @Override public void onDisconnected(CameraDevice d) { opened.countDown(); }
                @Override public void onError(CameraDevice d, int e) { opened.countDown(); }
            }, main);
            if (!opened.await(8, TimeUnit.SECONDS) || dev[0] == null)
                throw new IllegalStateException("相机打不开，可能被别的应用占着");

            final CountDownLatch configured = new CountDownLatch(1);
            dev[0].createCaptureSession(Arrays.asList(preview, reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session[0] = s;
                            configured.countDown();
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            configured.countDown();
                        }
                    }, main);
            if (!configured.await(8, TimeUnit.SECONDS) || session[0] == null)
                throw new IllegalStateException("相机预览没能启动");

            CaptureRequest.Builder pb = dev[0].createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            pb.addTarget(preview);
            session[0].setRepeatingRequest(pb.build(), null, main);

            Thread.sleep(1200); // 留一点取景时间，悬浮窗里能看见画面
            vibrate(c);
            CaptureRequest.Builder cb = dev[0].createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            cb.addTarget(reader.getSurface());
            try {
                int sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) == null
                        ? 90 : ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int rot = ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE))
                        .getDefaultDisplay().getRotation() * 90;
                int jr = wantFront ? (sensor - rot + 360) % 360 : (sensor + rot + 360) % 360;
                cb.set(CaptureRequest.JPEG_ORIENTATION, jr);
            } catch (Throwable ignored) {}
            session[0].capture(cb.build(), null, main);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result[0] = "拍照被打断了。";
            closeAll.run();
            done.countDown();
        } catch (Throwable e) {
            result[0] = "拍照失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            closeAll.run();
            done.countDown();
        }
    }

    private static void vibrate(Context c) {
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(45, 120));
            else v.vibrate(45);
        } catch (Throwable ignored) {}
    }

    // ==================== 本机识别 ====================

    /** ML Kit 英文标签 → 中文说法。识别全在本机，不联网。 */
    private static final Map<String, String> ZH = new HashMap<>();
    static {
        String[][] pairs = {
                {"person", "人"}, {"people", "人"}, {"human", "人"}, {"man", "男人"}, {"woman", "女人"},
                {"child", "孩子"}, {"baby", "婴儿"}, {"face", "人脸"}, {"selfie", "自拍"},
                {"cat", "猫"}, {"dog", "狗"}, {"bird", "鸟"}, {"fish", "鱼"}, {"horse", "马"},
                {"cow", "牛"}, {"sheep", "羊"}, {"animal", "动物"}, {"insect", "昆虫"},
                {"computer", "电脑"}, {"laptop", "笔记本电脑"}, {"desktop computer", "台式电脑"},
                {"keyboard", "键盘"}, {"mouse", "鼠标"}, {"monitor", "显示器"}, {"screen", "屏幕"},
                {"tablet", "平板"}, {"phone", "手机"}, {"mobile phone", "手机"}, {"cellphone", "手机"},
                {"camera", "相机"}, {"television", "电视"}, {"tv", "电视"}, {"remote control", "遥控器"},
                {"desk", "桌子"}, {"table", "桌子"}, {"chair", "椅子"}, {"sofa", "沙发"}, {"couch", "沙发"},
                {"bed", "床"}, {"window", "窗户"}, {"door", "门"}, {"wall", "墙"}, {"floor", "地板"},
                {"lamp", "台灯"}, {"light", "灯"}, {"book", "书"}, {"magazine", "杂志"},
                {"newspaper", "报纸"}, {"document", "文件"}, {"paper", "纸"}, {"pen", "笔"},
                {"cup", "杯子"}, {"bottle", "瓶子"}, {"bowl", "碗"}, {"plate", "盘子"},
                {"bread", "面包"}, {"cake", "蛋糕"}, {"fruit", "水果"}, {"apple", "苹果"},
                {"banana", "香蕉"}, {"orange", "橙子"}, {"pizza", "披萨"}, {"coffee", "咖啡"},
                {"tea", "茶"}, {"food", "食物"}, {"vegetable", "蔬菜"}, {"meat", "肉"},
                {"car", "汽车"}, {"vehicle", "车辆"}, {"truck", "卡车"}, {"bus", "公交车"},
                {"train", "火车"}, {"bicycle", "自行车"}, {"motorcycle", "摩托车"},
                {"airplane", "飞机"}, {"boat", "船"}, {"ship", "轮船"}, {"road", "道路"},
                {"street", "街道"}, {"bridge", "桥"}, {"building", "建筑"}, {"house", "房子"},
                {"city", "城市"}, {"sky", "天空"}, {"cloud", "云"}, {"sun", "太阳"},
                {"water", "水"}, {"sea", "海"}, {"beach", "沙滩"}, {"mountain", "山"},
                {"forest", "森林"}, {"tree", "树"}, {"grass", "草地"}, {"flower", "花"},
                {"plant", "植物"}, {"leaf", "叶子"}, {"garden", "花园"}, {"night", "夜景"},
                {"bag", "包"}, {"backpack", "背包"}, {"handbag", "手提包"}, {"shoe", "鞋"},
                {"clothes", "衣服"}, {"shirt", "衬衫"}, {"hat", "帽子"}, {"glasses", "眼镜"},
                {"watch", "手表"}, {"jewelry", "首饰"}, {"money", "钱"}, {"coin", "硬币"},
                {"toy", "玩具"}, {"game", "游戏"}, {"ball", "球"}, {"football", "足球"},
                {"basketball", "篮球"}, {"guitar", "吉他"}, {"piano", "钢琴"}, {"music", "音乐"},
                {"microphone", "麦克风"}, {"speaker", "音箱"}, {"flag", "旗帜"}, {"sign", "标志牌"},
                {"poster", "海报"}, {"whiteboard", "白板"}, {"stairs", "楼梯"}, {"hill", "小山"}
        };
        for (String[] p : pairs) ZH.put(p[0], p[1]);
    }

    private static String zh(String en) {
        String s = en == null ? "" : en.toLowerCase(Locale.US).trim();
        if (ZH.containsKey(s)) return ZH.get(s);
        for (Map.Entry<String, String> e : ZH.entrySet())
            if (s.contains(e.getKey())) return e.getValue();
        return en == null ? "" : en.trim();
    }

    private static String describe(Context c, byte[] jpeg, boolean saveAlbum) {
        if (jpeg == null || jpeg.length == 0) return "照片没拍到，再说一次试试。";
        Bitmap bmp = null;
        try {
            bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (bmp == null) return "照片读不出来，再说一次试试。";
            // 缩放后再识别，本机快很多
            Bitmap use = bmp;
            float sc = Math.max(bmp.getWidth(), bmp.getHeight()) > 960f
                    ? 960f / Math.max(bmp.getWidth(), bmp.getHeight()) : 1f;
            if (sc < 1f) {
                use = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(bmp.getWidth() * sc)),
                        Math.max(1, Math.round(bmp.getHeight() * sc)), true);
            }
            List<String> labels = new ArrayList<>();
            try {
                ImageLabeler labeler = ImageLabeling.getClient(new ImageLabelerOptions.Builder()
                        .setConfidenceThreshold(0.45f).build());
                List<ImageLabel> got = Tasks.await(labeler.process(InputImage.fromBitmap(use, 0)),
                        18, TimeUnit.SECONDS);
                Set<String> uniq = new LinkedHashSet<>();
                for (ImageLabel l : got) {
                    String z = zh(l.getText());
                    if (!TextUtils.isEmpty(z) && uniq.add(z)) {
                        labels.add(z);
                        if (labels.size() >= 3) break;
                    }
                }
                labeler.close();
            } catch (Throwable ignored) {}

            String words = "";
            try {
                TextRecognizer tr = TextRecognition.getClient(
                        new ChineseTextRecognizerOptions.Builder().build());
                Text t = Tasks.await(tr.process(InputImage.fromBitmap(use, 0)),
                        15, TimeUnit.SECONDS);
                StringBuilder sb = new StringBuilder();
                for (Text.TextBlock b : t.getTextBlocks()) {
                    String s = b.getText().replace("\n", " ").trim();
                    if (!s.isEmpty()) {
                        if (sb.length() > 0) sb.append("，");
                        sb.append(s);
                        if (sb.length() > 60) break;
                    }
                }
                words = sb.toString();
                tr.close();
            } catch (Throwable ignored) {}

            StringBuilder out = new StringBuilder("这是一张");
            if (labels.isEmpty()) out.append("照片");
            else out.append(String.join("、", labels)).append("的照片");
            if (!TextUtils.isEmpty(words)) out.append("，图上还写着：").append(words);
            out.append("。（本机离线识别，没有上传照片。）");
            if (saveAlbum) {
                String p = save(c, jpeg);
                out.append(p == null ? "照片没能存进相册。" : ("照片已存进手机相册：" + p + "。"));
            }
            return out.toString();
        } catch (Throwable e) {
            return "识别照片时出了点问题：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            try { if (bmp != null) bmp.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static String save(Context c, byte[] jpeg) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            String name = "小智拍照_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA)
                    .format(new Date()) + ".jpg";
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            if (Build.VERSION.SDK_INT >= 29)
                v.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_DCIM + "/小智MCP");
            Uri uri = c.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream os = c.getContentResolver().openOutputStream(uri)) {
                if (os == null) return null;
                os.write(jpeg);
                os.flush();
            }
            return name;
        } catch (Throwable e) {
            return null;
        }
    }
}
