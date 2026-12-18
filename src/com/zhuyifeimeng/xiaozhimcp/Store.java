package com.zhuyifeimeng.xiaozhimcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 本地数据：智能体配置与能力清单。 */
public class Store {

    public static class Feat {
        public String key, name, desc, perm;
        public boolean a11y;

        Feat(String key, String name, String desc, String perm, boolean a11y) {
            this.key = key; this.name = name; this.desc = desc; this.perm = perm; this.a11y = a11y;
        }
    }

    public static final Feat[] FEATURES = {
            new Feat("sms_send", "发送短信", "让小智按你的口述给指定号码发送短信", "android.permission.SEND_SMS", false),
            new Feat("sms_read", "查看最近短信", "读取最近收到的短信，为你念出来", "android.permission.READ_SMS", false),
            new Feat("call", "拨打电话", "说出号码或联系人，直接帮你拨号", "android.permission.CALL_PHONE", false),
            new Feat("call_log", "查看通话记录", "查询最近的通话记录", "android.permission.READ_CALL_LOG", false),
            new Feat("contacts", "查找联系人", "按姓名查找联系人号码", "android.permission.READ_CONTACTS", false),
            new Feat("music", "播放音乐", "按歌名播放、暂停、调音量", "", false),
            new Feat("wechat", "微信发消息", "本应用打开微信、搜联系人、发送；有微信分身会先问用哪个", "", true),
            // 打开应用、设闹钟不需要任何权限；只有手电筒要相机，所以不在开关这一层拦，
            // 让手电筒真正用到时再提示去给相机权限，免得用户为了「打开应用」被要相机。
            new Feat("apps", "快捷指令", "打开应用、关闭应用、回到桌面、开关手电筒、设定闹钟", "", false),
            new Feat("device", "查询设备状态", "查询电量、音量、网络与型号", "", false),
            new Feat("ocr", "屏幕识别（OCR）", "离线识别当前屏幕文字", "", false),
            new Feat("tap", "精准点击屏幕", "按屏幕上的文字或坐标精准点按钮、图标", "", true),
            new Feat("web", "联网搜索", "用手机流量/无线网搜索网页并念出摘要", "", false),
            new Feat("danmu", "直播弹幕", "挂后台持续读取抖音直播间弹幕", "", false),
            new Feat("photo", "拍照识别", "小智调用相机拍照，本机识别后只回传文字描述", "android.permission.CAMERA", false),
    };

    public static Feat feat(String key) {
        for (Feat f : FEATURES) if (f.key.equals(key)) return f;
        return null;
    }

    public static class Agent {
        public String id = "";
        public String name = "";
        public String url = "";
        public boolean auto = true;
        public Set<String> on = new LinkedHashSet<>();

        public String label(int index) {
            return TextUtils.isEmpty(name.trim()) ? ("智能体 " + (index + 1)) : name.trim();
        }

        public boolean isOn(String key) {
            return on.contains(key);
        }

        public int onCount() {
            int n = 0;
            for (Feat f : FEATURES) if (on.contains(f.key)) n++;
            return n;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("url", url);
                o.put("auto", auto);
                JSONArray a = new JSONArray();
                for (String s : on) a.put(s);
                o.put("on", a);
            } catch (Exception ignored) {}
            return o;
        }

        public static Agent from(JSONObject o) {
            Agent a = new Agent();
            a.id = o.optString("id", "");
            a.name = o.optString("name", "");
            a.url = o.optString("url", "");
            a.auto = o.optBoolean("auto", true);
            JSONArray arr = o.optJSONArray("on");
            if (arr != null) for (int i = 0; i < arr.length(); i++) a.on.add(arr.optString(i));
            return a;
        }
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("mcp", Context.MODE_PRIVATE);
    }

    /** 老版本建的智能体没有这些新能力，升级后一次性补上，否则小智看不到新工具。 */
    private static final String MIGRATE_161 = "feat_migrate_161";

    public static List<Agent> load(Context c) {
        SharedPreferences s = sp(c);
        boolean migrate = !s.getBoolean(MIGRATE_161, false);
        List<Agent> list = new ArrayList<>();
        String raw = s.getString("agents", "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    Agent a = Agent.from(o);
                    if (TextUtils.isEmpty(a.id)) a.id = UUID.randomUUID().toString();
                    list.add(a);
                }
            }
        } catch (Exception ignored) {}
        if (migrate) {
            // 只补一次；补完这次以后用户自己关掉的开关不会被强行打开。
            for (Agent a : list) {
                a.on.add("photo");
                a.on.add("tap");
                a.on.add("danmu");
                a.on.add("web");
            }
            save(c, list);
            s.edit().putBoolean(MIGRATE_161, true).apply();
        }
        return list;
    }

    public static void save(Context c, List<Agent> list) {
        JSONArray arr = new JSONArray();
        for (Agent a : list) arr.put(a.toJson());
        sp(c).edit().putString("agents", arr.toString()).apply();
    }

    public static void saveOne(Context c, Agent target) {
        List<Agent> list = load(c);
        boolean hit = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(target.id)) { list.set(i, target); hit = true; break; }
        }
        if (!hit) list.add(target);
        save(c, list);
    }

    public static void remove(Context c, String id) {
        List<Agent> list = load(c);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) { list.remove(i); break; }
        }
        save(c, list);
    }

    public static Agent byId(Context c, String id) {
        for (Agent a : load(c)) if (a.id.equals(id)) return a;
        return null;
    }

    public static Agent create(String name, String url) {
        Agent a = new Agent();
        a.id = UUID.randomUUID().toString();
        a.name = name == null ? "" : name;
        a.url = url == null ? "" : url.trim();
        for (Feat f : FEATURES) a.on.add(f.key);
        return a;
    }
}
