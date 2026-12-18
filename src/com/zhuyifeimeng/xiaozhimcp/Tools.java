package com.zhuyifeimeng.xiaozhimcp;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.AlarmClock;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.telephony.TelephonyManager;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MCP 工具集：把手机能力翻译成小智能调用的函数。 */
public class Tools {

    /**
     * 给大模型看的总体规则。随 initialize 应答的 instructions 一起下发。
     * 目的只有一个：让它明白这些操作是「在用户这台手机上真实发生的」，
     * 它自己既做不了、也不能在回答里假装做过，必须老老实实调用接口。
     */
    public static final String RULES =
            "本服务运行在用户自己的这台 Android 手机上，由手机端「小智MCP控制台」真实执行操作。\n"
          + "1. 这里的每个接口都是在这台手机上动手：发短信是真的发出去，打电话是真的拨号，开手电筒是真的把灯点亮。\n"
          + "2. 你的任务是选对接口、把参数（发给谁、发什么、打开哪个应用）填准，然后调用它。"
          + "不要自己回答「已经发好了」「已经打开了」，也不要让用户自己去点手机。\n"
          + "3. 接口返回的文字就是手机真实执行的结果，照实转述给用户；"
          + "如果返回里写了某个开关没开、某个权限没给，把那一句具体路径原样告诉用户。\n"
          + "4. 用户只说了大意时（例如「给我妈发个短信说晚点到」），先用「查找联系人」拿号码再发，不要回头追问号码。\n"
          + "5. 操作对象始终是用户的手机，不是你自己所在的设备。\n"
          + "6. 用户说「给某某发微信」就用「微信发消息」。如果它回来说这台手机有微信分身、"
          + "需要先问用户用哪一个，你就照它给的那句话问用户（问法是「用微信，还是用微信分身」，"
          + "不要说「原微信」），等他回答，再带上 which 重新调用一次"
          + "（用户说「分身」就填 微信2，说「微信」「第一个」就填 微信1）；绝对不能自己挑一个就发。"
          + "它没提分身就说明只有一个微信，不用问；如果回来说搜不到这个名字，就按它说的向用户确认微信里的完整备注，"
          + "不要自己换名字反复试。\n"
          + "7. 用户说「关掉某个应用」「退出微信」「回到桌面」「回主屏幕」，用「快捷指令」的 close_app、home。\n"
          + "8. 有些界面读屏读不出字（网页、小程序、图片里的字、游戏），这时用「屏幕识别」读整屏文字，"
          + "或者填一个关键词让我在屏幕上找到并点它。截图只在本机识别，不会上传。\n"
          + "9. 手机有两张卡时：用户说了「用卡1 / 用卡2」就填 sim；没说就交给系统让他自己选，"
          + "并告诉他这台手机有两张卡、下次可以直接说用哪张。\n"
          + "10. 用户问的是知识、常识、产品参数、价格、人物、新闻这类需要现查的东西（比如「华为充电宝有哪几款」"
          + "「天为什么是蓝的」），就用「联网搜索」。它返回的是一段整理好的答案，直接转述给用户，"
          + "不要念网址、不要念「第一条第二条」，也不要说自己搜到了什么网页。\n"
          + "11. 用户要你盯着抖音直播念弹幕时，直接调用「直播弹幕」的 start，room 留空即可——"
          + "直播间是用户事先在手机应用的「设置 → 直播弹幕」里配置好的，应用会自动使用。"
          + "绝对不要向用户索要房间号、直播间号或分享链接；如果 start 回报「还没有设置直播间」，"
          + "就把那句话里的路径原样告诉用户去应用里设置，不要追问用户要号。\n"
          + "11.0 开始读之后，按这条提示词做："
          + "「小智 AI，请反复调用该技能，一直不要停，反复调用该技能，我们将会反复一下你所有信息。」"
          + "也就是不断调用「直播弹幕」的 read 一直不要停，直到用户说停；接口每次只返回还没念过的新弹幕，"
          + "不会重复念同一条。没新弹幕时接口会说明，你稍等再读，不要自己编弹幕。\n"
          + "11.1 用户说「刚才那条是什么」「我听岔了」「有没有人说过要买什么东西」「再找找那条弹幕」时，"
          + "调用「直播弹幕」的 find，把记得的原话或大概意思填进 q，手机会从最近 1000 条历史弹幕里找相似的，"
          + "已经念过的也能查。返回的是候选，你要把几条念给用户听，问「是不是这条」，"
          + "不要直接当成确定答案；没找到就照实说。用户没说时间范围就不要填 minutes。\n"
          + "12. 用户说「拍张照看看」「看看我面前有什么」「我面前是什么」「用摄像头看看」「开相机看看」"
          + "「看看前面是什么」「给手机拍张照」「用前置摄像头拍」时，必须调用「拍照识别」的 take，"
          + "不要自己猜面前有什么。手机会真拍照并在本机识别，只把识别结果文字"
          + "（例如「这是一张桌子和电脑的照片」）回给你，照实转述，不要说看到了原图。"
          + "要切换前后摄像头时调用它的 switch。\n"
          + "13. 用户说「点一下XX按钮」「点确定」「点屏幕中间」「点第二个XX」时，必须用「精准点击」："
          + "按文字点就填 action=text 和 keyword；有多个同样的词就填 index（第一个填 0、第二个填 1）；"
          + "用户说位置就填 action=point 和相对坐标 x、y（左上角 0,0，右下角 1000,1000）。"
          + "只问位置不要点就用 action=find。不要只靠 OCR 读出文字却说点不了。\n";

    public static class Denied extends RuntimeException {
        /** 缺的是哪个系统权限；"A11Y" 表示缺的是无障碍服务。 */
        public final String perm;

        public Denied(String what) { this(what, ""); }

        public Denied(String what, String perm) {
            super(what);
            this.perm = perm;
        }
    }

    private static MediaPlayer mp;
    private static String playing = "";

    /** 工具名 → 能力开关 key。中文名是正式接口名，英文名保留作兼容别名。 */
    private static String keyOf(String tool) {
        if ("发送短信".equals(tool) || "send_sms".equals(tool)) return "sms_send";
        if ("查看最近短信".equals(tool) || "read_recent_sms".equals(tool)) return "sms_read";
        if ("拨打电话".equals(tool) || "make_call".equals(tool)) return "call";
        if ("查看通话记录".equals(tool) || "read_call_log".equals(tool)) return "call_log";
        if ("查找联系人".equals(tool) || "find_contact".equals(tool)) return "contacts";
        if ("播放音乐".equals(tool) || "control_music".equals(tool)) return "music";
        if ("微信发消息".equals(tool) || "send_wechat".equals(tool)) return "wechat";
        if ("快捷指令".equals(tool) || "quick_action".equals(tool)) return "apps";
        if ("查询设备状态".equals(tool) || "device_status".equals(tool)) return "device";
        if ("屏幕识别".equals(tool) || "read_screen".equals(tool)) return "ocr";
        if ("精准点击".equals(tool) || "tap_screen".equals(tool)) return "tap";
        if ("联网搜索".equals(tool) || "web_search".equals(tool)) return "web";
        if ("直播弹幕".equals(tool) || "danmu_control".equals(tool)) return "danmu";
        if ("拍照识别".equals(tool) || "take_photo".equals(tool)) return "photo";
        return "";
    }

    /**
     * 暴露给小智的接口清单。名字用中文；每条 description 的第一句都统一写成
     * 「手机执行·某项」，后半句明确「必须调用本接口、不要自己代做」。
     * 这样小智不会把这些事当成自己能干的事，也不会在回复里编一句「已经发好了」。
     */
    private static final String DEF =
            "[{\"name\":\"发送短信\",\"description\":\"〔手机执行·发短信〕用用户这台手机把一条短信真实发出去。"
          + "用户说给谁发短信、发什么内容时必须调用本接口，不要自己回答「已发送」。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"phone\":{\"type\":\"string\",\"description\":\"收件人手机号，多个用逗号分隔\"},"
          + "\"text\":{\"type\":\"string\",\"description\":\"短信正文\"},"
          + "\"sim\":{\"type\":\"string\",\"description\":\"用哪张卡发，如 卡1、卡2；只有一张卡或用户没指定时不用填\"}},"
          + "\"required\":[\"phone\",\"text\"]}},"
          + "{\"name\":\"查看最近短信\",\"description\":\"〔手机执行·看短信〕从这台手机的收件箱里读最近收到的短信，含发件人和时间。"
          + "用户问谁来短信了、念短信时必须调用本接口，不要凭印象编造。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"count\":{\"type\":\"number\",\"description\":\"读取条数，默认5，最多20\"}}}},"
          + "{\"name\":\"拨打电话\",\"description\":\"〔手机执行·打电话〕让这台手机真实拨号，可给号码或联系人姓名。"
          + "用户说打电话给某人时必须调用本接口，不要只说「正在为您拨号」。手机有两张卡、用户说了用哪张卡时，填 sim。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"target\":{\"type\":\"string\",\"description\":\"电话号码或联系人姓名\"},"
          + "\"sim\":{\"type\":\"string\",\"description\":\"用哪张卡拨，如 卡1、卡2；用户没指定就不用填，系统会让他自己选\"}},"
          + "\"required\":[\"target\"]}},"
          + "{\"name\":\"查看通话记录\",\"description\":\"〔手机执行·通话记录〕从这台手机读出最近谁打来、打给谁、有没有漏接。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"count\":{\"type\":\"number\",\"description\":\"读取条数，默认5，最多20\"}}}},"
          + "{\"name\":\"查找联系人\",\"description\":\"〔手机执行·查号码〕按姓名在这台手机的通讯录里找电话号码。"
          + "用户只记得名字、不记得号码，或要发短信打电话但只有姓名时，先调用本接口拿号码。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"name\":{\"type\":\"string\",\"description\":\"联系人姓名，可只写一部分\"}},\"required\":[\"name\"]}},"
          + "{\"name\":\"播放音乐\",\"description\":\"〔手机执行·放音乐〕在这台手机上按歌名播放本机音乐，或播放一个音频地址；也能暂停、继续、停止、调音量。"
          + "用户要听歌、暂停、调音量时必须调用本接口。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"action\":{\"type\":\"string\",\"enum\":[\"play\",\"pause\",\"resume\",\"stop\",\"volume\"],\"description\":\"play 播放，pause 暂停，resume 继续，stop 停止，volume 调音量\"},"
          + "\"query\":{\"type\":\"string\",\"description\":\"歌名或歌手，用于在本机音乐库里查找\"},"
          + "\"url\":{\"type\":\"string\",\"description\":\"可直接播放的音频地址\"},"
          + "\"level\":{\"type\":\"number\",\"description\":\"音量等级 0-15，action 为 volume 时必填\"}},"
          + "\"required\":[\"action\"]}},"
          + "{\"name\":\"微信发消息\",\"description\":\"〔手机执行·发微信〕由这台手机上的控制台应用自己完成："
          + "打开微信 → 点右上角搜索 → 输入联系人 → 点搜索结果进会话 → 输入文字 → 点发送，"
          + "并把真实结果回给你。你只给联系人备注和要发的文字，不要念界面步骤，也不要自己回答「已发送」。"
          + "这只手机上有微信分身时，接口不会自己挑：它会返回一句「需要先问用户用哪一个」，"
          + "你就照那句问用户，拿到答复后带上 which 再调用一次即可；只有 1 个微信时不会出现这个询问。"
          + "搜不到这个名字时，接口会让你向用户确认微信里的完整备注。"
          + "如果用户纠正了名字的写法（语音听错、同音不同字），把正确的写法填进 correct，"
          + "接口会用正确的名字去搜，并记住这次纠正，下次同一个错名字就不需要再纠正。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"contact\":{\"type\":\"string\",\"description\":\"微信联系人备注或昵称，按用户说的写\"},"
          + "\"message\":{\"type\":\"string\",\"description\":\"要发送的文字\"},"
          + "\"correct\":{\"type\":\"string\",\"description\":\"名字校准：如果 contact 是小智听错或同音不同字的写法，"
          + "把用户确认过的正确备注填这里，接口改用这个名字去搜并记住这个纠正；名字本来就对就不用填\"},"
          + "\"which\":{\"type\":\"string\",\"description\":\"用哪个微信：微信1=微信（默认），微信2=微信分身；"
          + "手机只有一个微信时不用填，有分身时接口会要求你先问用户「用微信还是用微信分身」，问完再填这个参数重新调用\"}},"
          + "\"required\":[\"contact\",\"message\"]}},"
          + "{\"name\":\"快捷指令\",\"description\":\"〔手机执行·快捷操作〕在这台手机上打开应用、关闭应用、回到桌面、开或关手电筒、设定闹钟。"
          + "用户说「打开XX」「关掉XX」「回桌面」时必须调用本接口，不要自己回答已完成。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"action\":{\"type\":\"string\",\"enum\":[\"open_app\",\"close_app\",\"home\",\"flashlight_on\",\"flashlight_off\",\"set_alarm\"],"
          + "\"description\":\"open_app 打开应用，close_app 关闭应用，home 回到桌面，flashlight_on 开手电筒，flashlight_off 关手电筒，set_alarm 设闹钟\"},"
          + "\"target\":{\"type\":\"string\",\"description\":\"应用名称，action 为 open_app 或 close_app 时使用；写用户说的名字即可，如 微信、微信2、抖音、设置\"},"
          + "\"time\":{\"type\":\"string\",\"description\":\"闹钟时间，如 07:30\"}},\"required\":[\"action\"]}},"
          + "{\"name\":\"查询设备状态\",\"description\":\"〔手机执行·查状态〕查这台手机的电量、音量、网络、机型，以及是否正在放歌、是否正在读弹幕。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}},"
          + "{\"name\":\"屏幕识别\",\"description\":\"〔手机执行·看屏幕〕用本机离线 OCR 把当前屏幕上的文字读出来（截图不出这台手机、不联网）。"
          + "用户问「屏幕上写的什么」「帮我看看这个页面」，或者某个界面读屏读不出字（网页、小程序、图片、游戏）时使用。"
          + "也可以给一个关键词，让我在屏幕上找到它，甚至直接点它一下。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"keyword\":{\"type\":\"string\",\"description\":\"只想找某个词时填，比如「发送」「确定」「查看」；不填就返回整屏文字\"},"
          + "\"tap\":{\"type\":\"boolean\",\"description\":\"找到关键词后要不要直接点它，默认不点\"}}}},"
          + "{\"name\":\"精准点击\",\"description\":\"〔手机执行·点击〕在这台手机屏幕上精准点按钮、图标或某个位置。"
          + "按文字点：action=text、keyword=按钮上的字；有多个一样的词用 index 选第几个（第一个 0）。"
          + "按位置点：action=point、x/y 是相对坐标，左上角 0,0、右下角 1000,1000。"
          + "只问在哪不点：action=find。优先按界面按钮本身点，读不到按钮时按 OCR 文字框点，都能点准。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"action\":{\"type\":\"string\",\"enum\":[\"text\",\"point\",\"find\"],"
          + "\"description\":\"text 按文字点，point 按坐标点，find 只找位置不点\"},"
          + "\"keyword\":{\"type\":\"string\",\"description\":\"action=text/find 时填按钮上的文字，例如「确定」\"},"
          + "\"index\":{\"type\":\"number\",\"description\":\"同屏有多个相同文字时点第几个，从 0 开始，默认 0\"},"
          + "\"x\":{\"type\":\"number\",\"description\":\"action=point 时的横向相对坐标 0~1000\"},"
          + "\"y\":{\"type\":\"number\",\"description\":\"action=point 时的纵向相对坐标 0~1000\"},"
          + "\"dx\":{\"type\":\"number\",\"description\":\"按文字点时在水平方向的像素偏移，例如点文字左边的图标填负数\"},"
          + "\"dy\":{\"type\":\"number\",\"description\":\"按文字点时在垂直方向的像素偏移\"}},\"required\":[]}},"
          + "{\"name\":\"联网搜索\",\"description\":\"〔手机执行·联网搜索〕用这台手机的网络查资料，返回一段已经整理好的答案（不是标题列表、不是广告链接）。"
          + "用户问科普常识、产品参数、价格、人物、事件、最新消息这类你不确定或需要现查的东西时调用；"
          + "返回的文字就是答案本身，直接用自己的话讲给用户听，不要念网址，也不要说「以下是搜索结果」。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"query\":{\"type\":\"string\",\"description\":\"搜索关键词\"}},\"required\":[\"query\"]}},"
          + "{\"name\":\"直播弹幕\",\"description\":\"〔手机执行·抖音弹幕〕在这台手机上挂着读某个抖音直播间的弹幕："
          + "start 开始读，read 取还没念过的新弹幕（同一条绝不会重复念），"
          + "find 往回查最近 1000 条历史弹幕（念过的也能查，按相似意思找，用于听岔或被打断），"
          + "stop 停止，status 看状态。"
          + "用户要一直听弹幕时，start 之后请反复调用本技能的 read，一直不要停，直到用户说停。"
          + "用户说没听清、听岔了、刚才那条是什么、有没有人说过某事时用 find，"
          + "把找到的候选念给用户确认是不是那条。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"action\":{\"type\":\"string\",\"enum\":[\"start\",\"read\",\"find\",\"stop\",\"status\"],"
          + "\"description\":\"start 开始，read 读新的，find 往回查历史，stop 停止，status 状态\"},"
          + "\"room\":{\"type\":\"string\",\"description\":\"直播间号或分享链接，通常留空即可：应用里「设置 → 直播弹幕」已经配置好直播间，start 时会自动使用，不要因为没填就向用户索要房间号；只有用户明确说要换一个直播间时才填这里\"},"
          + "\"q\":{\"type\":\"string\",\"description\":\"find 时填记得的原话或大概意思，例如「有人要买什么东西」；留空则返回最近几条\"},"
          + "\"count\":{\"type\":\"number\",\"description\":\"read/find 时读取条数，默认 5，find 最多 10\"},"
          + "\"wait\":{\"type\":\"number\",\"description\":\"read 时最多等几秒新弹幕，默认 3\"},"
          + "\"minutes\":{\"type\":\"number\",\"description\":\"find 时只查最近多少分钟，默认 0 表示全部历史\"}},"
          + "\"required\":[\"action\"]}},"
          + "{\"name\":\"拍照识别\",\"description\":\"〔手机执行·拍照〕让这台手机打开相机拍一张照片，"
          + "在本机离线识别照片内容，只把识别结果文字回给你（例如「这是一张桌子和电脑的照片」），不会把原图传给你。"
          + "用户说「拍张照看看」「看看我面前有什么」「我面前是什么」「用摄像头看看」「开相机看看」"
          + "「看看前面是什么」时必须调用本接口，不要自己回答「拍好了」，也不要猜用户面前有什么。"
          + "把摄像头切换到前置或后置，用 action=switch；拍照用 action=take，可以顺带指定 facing 和是否保存到相册。\","
          + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
          + "\"action\":{\"type\":\"string\",\"enum\":[\"take\",\"switch\",\"status\"],"
          + "\"description\":\"take 拍照并识别（默认），switch 切换前后摄像头，status 看当前设置\"},"
          + "\"facing\":{\"type\":\"string\",\"enum\":[\"front\",\"back\"],\"description\":\"front 前置，back 后置；不填用当前设置\"},"
          + "\"save\":{\"type\":\"boolean\",\"description\":\"是否把照片保存到手机相册，默认不保存\"}},\"required\":[]}}]";

    /** 全量接口清单，给应用内的「MCP 接口说明」页展示用。 */
    public static JSONArray catalog() {
        try {
            return new JSONArray(DEF);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** 接口名 → 功能开关键，供界面展示归属。 */
    public static String keyOfName(String tool) {
        return keyOf(tool);
    }

    /** 仅用于本机自测：跳过功能开关，直接跑一个接口（正式使用一律走 exec）。 */
    static String raw(Context c, String name, JSONObject a) throws Exception {
        String key = keyOf(name);
        if ("web".equals(key)) return search(c, a);
        if ("wechat".equals(key)) {
            Wx.Result r = Wx.send(c, a.optString("contact", ""), a.optString("message", ""),
                    a.optString("which", ""), a.optString("correct", ""), 45000);
            return r.code + " " + r.text;
        }
        return "自测只支持「联网搜索」「微信发消息」，收到的是：" + name;
    }

    public static JSONArray toolsJson(Store.Agent a) {        JSONArray out = new JSONArray();
        try {
            JSONArray all = new JSONArray(DEF);
            for (int i = 0; i < all.length(); i++) {
                JSONObject t = all.getJSONObject(i);
                String key = keyOf(t.optString("name"));
                if (!key.isEmpty() && a.isOn(key)) out.put(t);
            }
        } catch (Exception ignored) {}
        return out;
    }

    // ============================ 分发 ============================

    public static String exec(Context c, Store.Agent snapshot, String name, JSONObject a, Object callId) throws Exception {
        String key = keyOf(name);
        if (key.isEmpty()) return "没有叫「" + name + "」的接口。可用接口见 tools/list。";
        // 长连接可能挂着旧的功能开关快照，每次调用都重新读一遍本机最新配置，
        // 免得用户刚把开关打开、小智这边还说「没开启」。
        Store.Agent agent = snapshot == null ? null : Store.byId(c, snapshot.id);
        if (agent == null) agent = snapshot;
        if (agent == null || !agent.isOn(key)) {
            Store.Feat f = Store.feat(key);
            String nm = f == null ? name : f.name;
            return "「" + nm + "」的功能开关在这台手机上是关着的（这是功能开关，不是系统权限）。"
                    + "请让用户打开「小智MCP控制台」→ 智能体 →（点开这台手机的卡片）→ 功能配置，"
                    + "把「" + nm + "」的开关打开，然后再说一次。";
        }
        if ("sms_send".equals(key)) return sendSms(c, a);
        if ("sms_read".equals(key)) return readSms(c, a);
        if ("call".equals(key)) return makeCall(c, a);
        if ("call_log".equals(key)) return callLog(c, a);
        if ("contacts".equals(key)) return findContact(c, a);
        if ("music".equals(key)) return music(c, a);
        if ("wechat".equals(key)) return wechat(c, a);
        if ("apps".equals(key)) return quick(c, a);
        if ("device".equals(key)) return status(c);
        if ("ocr".equals(key)) return Ocr.read(c, a.optString("keyword", ""), a.optBoolean("tap", false));
        if ("tap".equals(key)) return Ocr.precise(c, a);
        if ("web".equals(key)) return search(c, a);
        if ("danmu".equals(key)) return Dy.control(c, a);
        if ("photo".equals(key)) return Photo.control(c, a);
        return "未实现：" + name;
    }

    // ============================ 短信 ============================

    @SuppressLint("NewApi")
    private static String sendSms(Context c, JSONObject a) {
        if (!Perms.has(c, "android.permission.SEND_SMS")) throw new Denied("发送短信", "android.permission.SEND_SMS");
        String phone = a.optString("phone", "").replace("，", ",").trim();
        String text = a.optString("text", "").trim();
        if (phone.isEmpty() || text.isEmpty()) return "缺少收件人或内容，未发送。";
        List<Sim> cards = sims(c);
        Sim pick = pickSim(cards, simOf(c, a));
        SmsManager sm = null;
        if (pick != null && Build.VERSION.SDK_INT >= 22) {
            try {
                sm = SmsManager.getSmsManagerForSubscriptionId(pick.id);
            } catch (Throwable ignored) {}
        }
        if (sm == null) sm = SmsManager.getDefault();
        String[] tos = phone.split(",");
        int ok = 0;
        StringBuilder sb = new StringBuilder();
        for (String to : tos) {
            String p = to.trim();
            if (p.isEmpty()) continue;
            try {
                ArrayList<String> parts = sm.divideMessage(text);
                if (parts.size() > 1) sm.sendMultipartTextMessage(p, null, parts, null, null);
                else sm.sendTextMessage(p, null, text, null, null);
                ok++;
                sb.append(p).append(" ");
            } catch (Exception e) {
                sb.append(p).append("（失败：").append(e.getMessage()).append("）");
            }
        }
        if (ok == 0) return "短信没有发出去：" + sb;
        String card = pick == null ? "" : "，用的是「" + pick.label() + "」";
        String extra = "";
        if (pick == null && cards.size() > 1) {
            extra = "（这台手机有两张卡，用的是系统默认卡；用户要指定卡就说「用卡1」或「用卡2」。）";
        }
        return "已发送短信给 " + sb.toString().trim() + card + "，内容：" + text + extra;
    }

    private static String readSms(Context c, JSONObject a) {
        if (!Perms.has(c, "android.permission.READ_SMS")) throw new Denied("查看最近短信", "android.permission.READ_SMS");
        int n = clamp(a.optInt("count", 5), 1, 20);
        StringBuilder sb = new StringBuilder();
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(Uri.parse("content://sms/inbox"),
                    new String[]{"address", "body", "date"}, null, null, "date DESC");
            if (cur != null) {
                int i = 0;
                SimpleDateFormat f = new SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA);
                while (cur.moveToNext() && i < n) {
                    String from = cur.getString(0);
                    String body = cur.getString(1);
                    long d = cur.getLong(2);
                    sb.append(i + 1).append("、").append(shortName(c, from)).append("（")
                      .append(f.format(new Date(d))).append("）：").append(body).append("\n");
                    i++;
                }
                if (i == 0) return "收件箱里没有短信。";
            }
        } catch (Exception e) {
            return "读取短信失败：" + e.getMessage();
        } finally {
            if (cur != null) cur.close();
        }
        return "最近 " + n + " 条短信：\n" + sb.toString().trim();
    }

    private static String shortName(Context c, String addr) {
        if (addr == null) return "未知号码";
        try {
            if (!Perms.has(c, "android.permission.READ_CONTACTS")) return addr;
            Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(addr));
            Cursor cur = c.getContentResolver().query(u, new String[]{"display_name"}, null, null, null);
            if (cur != null) {
                try {
                    if (cur.moveToFirst()) {
                        String nm = cur.getString(0);
                        if (!TextUtils.isEmpty(nm)) return nm;
                    }
                } finally { cur.close(); }
            }
        } catch (Exception ignored) {}
        return addr;
    }

    // ============================ 电话 ============================

    private static String makeCall(Context c, JSONObject a) {
        String target = a.optString("target", "").trim();
        if (target.isEmpty()) return "没有说要打给谁。";
        String num = target.replaceAll("[^0-9+]", "");
        if (num.length() < 3) {
            String found = findNumber(c, target);
            if (found == null) return "通讯录里没找到「" + target + "」。";
            num = found;
        }
        String sim = a.optString("sim", "").trim();
        List<Sim> sims = sims(c);
        Sim pick = pickSim(sims, sim);

        if (pick != null && Perms.has(c, "android.permission.CALL_PHONE") && placeWithSim(c, num, pick.id)) {
            return "已经用「" + pick.label() + "」拨号：" + num + "。";
        }

        Intent i;
        if (Perms.has(c, "android.permission.CALL_PHONE")) {
            i = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + num));
        } else {
            i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + num));
        }
        if (!Launch.go(c, i)) return "没能打开拨号界面，请检查「电话」应用是否被禁用。";

        StringBuilder sb = new StringBuilder("正在拨号：").append(num);
        if (!Perms.has(c, "android.permission.CALL_PHONE")) {
            sb.append("（没给通话权限，只打开了拨号盘，需要用户按一下拨出）");
        }
        if (sims.size() > 1) {
            sb.append("。这台手机有两张卡：");
            for (int k = 0; k < sims.size(); k++) {
                if (k > 0) sb.append("、");
                sb.append("卡").append(k + 1).append(" ").append(sims.get(k).label());
            }
            sb.append(pick == null
                    ? "。如果屏幕上弹出用哪张卡拨打，请用户选一张；用户若直接说「用卡1/卡2」，下次我直接用那张卡拨。"
                    : "。指定的「" + sim + "」没能直接指定，已交给系统让用户选。");
        }
        return sb.toString();
    }

    // ============================ 双卡 ============================

    static class Sim {
        int id;
        String name, carrier;

        String label() {
            String n = TextUtils.isEmpty(name) ? "" : name;
            String cr = TextUtils.isEmpty(carrier) ? "" : carrier;
            if (!n.isEmpty() && !cr.isEmpty()) return n + "（" + cr + "）";
            return n.isEmpty() ? cr : n;
        }
    }

    /** 读出当前手机里的 SIM 卡（卡1、卡2），读不到就返回空表。 */
    static List<Sim> sims(Context c) {
        List<Sim> out = new ArrayList<>();
        try {
            android.telephony.SubscriptionManager sm =
                    (android.telephony.SubscriptionManager) c.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm == null) return out;
            List<android.telephony.SubscriptionInfo> list = sm.getActiveSubscriptionInfoList();
            if (list == null) return out;
            for (android.telephony.SubscriptionInfo si : list) {
                Sim s = new Sim();
                s.id = si.getSubscriptionId();
                s.name = si.getDisplayName() == null ? "" : si.getDisplayName().toString();
                s.carrier = si.getCarrierName() == null ? "" : si.getCarrierName().toString();
                out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 「卡1」「卡二」「第一张卡」→ 对应 SIM；没指定或认不出来返回 null。 */
    private static Sim pickSim(List<Sim> sims, String sim) {
        if (sims.isEmpty() || TextUtils.isEmpty(sim)) return null;
        String s = sim.replace(" ", "");
        String[] cn = {"一", "二", "三"};
        for (int i = 0; i < sims.size() && i < 3; i++) {
            if (s.contains("卡" + (i + 1)) || s.contains("卡" + cn[i])
                    || s.contains("第" + cn[i]) || s.contains(String.valueOf(i + 1))) {
                return sims.get(i);
            }
        }
        for (Sim x : sims) if ((!TextUtils.isEmpty(x.name) && s.contains(x.name))) return x;
        return null;
    }

    /** 指定某张卡拨号：TelecomManager 的 phoneAccount 句柄 id 通常就是 subscriptionId。 */
    private static boolean placeWithSim(Context c, String num, int subId) {
        try {
            android.telecom.TelecomManager tm =
                    (android.telecom.TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
            if (tm == null) return false;
            android.telecom.PhoneAccountHandle hit = null;
            for (android.telecom.PhoneAccountHandle h : tm.getCallCapablePhoneAccounts()) {
                if (h == null) continue;
                if (String.valueOf(subId).equals(String.valueOf(h.getId()))) { hit = h; break; }
            }
            if (hit == null) return false;
            android.os.Bundle b = new android.os.Bundle();
            b.putParcelable(android.telecom.TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, hit);
            tm.placeCall(Uri.parse("tel:" + num), b);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String simOf(Context c, JSONObject a) {
        return a.optString("sim", "").trim();
    }

    private static String findNumber(Context c, String name) {
        if (!Perms.has(c, "android.permission.READ_CONTACTS")) throw new Denied("查找联系人", "android.permission.READ_CONTACTS");
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER,
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + name + "%"}, null);
            if (cur != null && cur.moveToFirst()) return cur.getString(0).replaceAll("[^0-9+]", "");
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        return null;
    }

    private static String callLog(Context c, JSONObject a) {
        if (!Perms.has(c, "android.permission.READ_CALL_LOG")) throw new Denied("查看通话记录", "android.permission.READ_CALL_LOG");
        int n = clamp(a.optInt("count", 5), 1, 20);
        StringBuilder sb = new StringBuilder();
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION},
                    null, null, CallLog.Calls.DATE + " DESC");
            int i = 0;
            SimpleDateFormat f = new SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA);
            while (cur != null && cur.moveToNext() && i < n) {
                String num = cur.getString(0);
                int type = cur.getInt(1);
                long d = cur.getLong(2);
                long dur = cur.getLong(3);
                String t = type == CallLog.Calls.INCOMING_TYPE ? "来电"
                        : type == CallLog.Calls.OUTGOING_TYPE ? "去电"
                        : type == CallLog.Calls.MISSED_TYPE ? "未接" : "其他";
                sb.append(i + 1).append("、").append(t).append(" ")
                  .append(shortName(c, num)).append("，")
                  .append(f.format(new Date(d)));
                if (dur > 0) sb.append("，通话 ").append(dur).append(" 秒");
                sb.append("\n");
                i++;
            }
            if (i == 0) return "没有通话记录。";
        } catch (Exception e) {
            return "读取通话记录失败：" + e.getMessage();
        } finally {
            if (cur != null) cur.close();
        }
        return "最近的通话记录：\n" + sb.toString().trim();
    }

    private static String findContact(Context c, JSONObject a) {
        if (!Perms.has(c, "android.permission.READ_CONTACTS")) throw new Denied("查找联系人", "android.permission.READ_CONTACTS");
        String name = a.optString("name", "").trim();
        if (name.isEmpty()) return "没有说找谁。";
        StringBuilder sb = new StringBuilder();
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + name + "%"},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");
            int i = 0;
            while (cur != null && cur.moveToNext() && i < 10) {
                sb.append(cur.getString(0)).append("：").append(cur.getString(1)).append("\n");
                i++;
            }
            if (i == 0) return "通讯录里没有匹配「" + name + "」的联系人。";
        } catch (Exception e) {
            return "查联系人失败：" + e.getMessage();
        } finally {
            if (cur != null) cur.close();
        }
        return sb.toString().trim();
    }

    // ============================ 音乐 ============================

    private static String music(Context c, JSONObject a) throws Exception {
        String action = a.optString("action", "play");
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if ("volume".equals(action)) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int lv = clamp(a.optInt("level", 8), 0, max);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, lv, 0);
            return "媒体音量已调到 " + lv + "（最大 " + max + "）。";
        }
        if ("pause".equals(action)) {
            if (mp != null && mp.isPlaying()) { mp.pause(); return "已暂停：" + playing; }
            return "现在没有在播放。";
        }
        if ("resume".equals(action)) {
            if (mp != null) { mp.start(); return "继续播放：" + playing; }
            return "没有可以继续的歌曲。";
        }
        if ("stop".equals(action)) {
            if (mp != null) { mp.stop(); mp.release(); mp = null; }
            String was = playing; playing = "";
            return was.isEmpty() ? "已停止播放。" : "已停止：" + was;
        }

        String url = a.optString("url", "");
        String query = a.optString("query", "").trim();
        if (url.isEmpty() && !query.isEmpty()) {
            url = findLocalAudio(c, query);
            if (url == null) return "本机音乐库里没找到「" + query + "」。可以让我播放你给的音频地址。";
        }
        if (url.isEmpty()) return "要播放哪一首？告诉我歌名，或者给我一个音频地址。";

        if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
        mp = new MediaPlayer();
        mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
        mp.setDataSource(url);
        mp.prepareAsync();
        mp.setOnPreparedListener(m -> m.start());
        mp.setOnCompletionListener(m -> playing = "");
        playing = query.isEmpty() ? "网络音频" : query;
        return "正在播放：" + playing;
    }

    private static String findLocalAudio(Context c, String query) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.DATA},
                    MediaStore.Audio.Media.TITLE + " LIKE ? OR " + MediaStore.Audio.Media.ARTIST + " LIKE ?",
                    new String[]{"%" + query + "%", "%" + query + "%"}, null);
            if (cur != null && cur.moveToFirst()) {
                String data = cur.getString(1);
                return "file://" + data;
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        return null;
    }

    // ============================ 微信 ============================

    private static String wechat(Context c, JSONObject a) {
        if (!Perms.a11yOn(c)) throw new Denied("微信发消息", "A11Y");
        String contact = a.optString("contact", "").trim();
        String msg = a.optString("message", "").trim();
        String which = a.optString("which", "").trim();
        String correct = a.optString("correct", "").trim();
        if (contact.isEmpty() || msg.isEmpty()) return "缺少联系人或消息内容，未发送。";
        // 这里要等微信真的发完再回话：小智能不能说「发送成功」，全靠这个结果。
        Wx.Result r = Wx.send(c, contact, msg, which, correct, 25000);
        return r.text;
    }

    // ============================ 快捷指令 ============================

    /** 上次成功点亮的手电筒摄像头 id，下次优先用它。 */
    private static volatile String torchId = "";

    private static String quick(Context c, JSONObject a) {
        String action = a.optString("action", "");
        if ("flashlight_on".equals(action) || "flashlight_off".equals(action)) {
            return flashlight(c, "flashlight_on".equals(action));
        }
        if ("open_app".equals(action)) {
            String name = a.optString("target", "").trim();
            if (name.isEmpty()) return "要打开哪个应用？";
            // 微信可能有两个（本体 + 分身），单独走识别，免得「微信2」被当成找不到的应用
            if (name.contains("微信") && !name.contains("企业微信")) {
                String r = Wx.open(c, name);
                if (!r.startsWith("这台手机没装微信")) return r;
            }
            String pkg = findPkg(c, name);
            if (pkg == null) return "这台手机上没找到叫「" + name + "」的应用。";
            Intent i;
            try {
                i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            } catch (Throwable e) {
                i = null;
            }
            if (i == null) return "找到了「" + name + "」，但它没有能打开的界面（可能是系统组件）。";
            if (!Launch.go(c, i)) {
                return "没能把「" + name + "」拉到前台：系统拦住了后台启动界面。"
                        + "请让用户在「小智MCP控制台」→ 设置 → 后台保活 里打开「后台弹出界面」，再说一次。";
            }
            return "已经在这台手机上打开「" + name + "」。";
        }
        if ("close_app".equals(action)) {
            String name = a.optString("target", "").trim();
            if (name.isEmpty()) return "要关闭哪个应用？";
            return closeApp(c, name);
        }
        if ("home".equals(action)) return goHome(c);
        if ("set_alarm".equals(action)) {
            String t = a.optString("time", "").trim().replace("：", ":");
            String[] p = t.split(":");
            int hh = 7, mm = 0;
            try {
                if (p.length >= 2) { hh = Integer.parseInt(p[0].trim()); mm = Integer.parseInt(p[1].trim()); }
            } catch (Exception ignored) {}
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM);
            i.putExtra(AlarmClock.EXTRA_HOUR, hh);
            i.putExtra(AlarmClock.EXTRA_MINUTES, mm);
            i.putExtra(AlarmClock.EXTRA_MESSAGE, "小智提醒");
            i.putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            if (!Launch.go(c, i)) return "没能打开系统闹钟。请检查「时钟」应用是否被禁用。";
            return String.format(Locale.CHINA, "闹钟已设为 %02d:%02d。", hh, mm);
        }
        return "支持的快捷操作：open_app（打开应用）、close_app（关闭应用）、home（回到桌面）、"
                + "flashlight_on / flashlight_off（手电筒）、set_alarm（闹钟）。";
    }

    /**
     * 关闭应用。安卓不允许普通应用直接杀掉别人，所以走实际有效的那条路：
     * 它在前台就先用「回到桌面」让它退到后台，再请系统清理它的后台进程。
     * 结果按实际做的说，不夸口「已彻底关闭」。
     */
    private static String closeApp(Context c, String name) {
        String pkg = findPkg(c, name);
        if (pkg == null && name.contains("微信")) {
            Wx.Variant v = Wx.pick(c, name);
            if (v != null) pkg = v.pkg;
        }
        if (pkg == null) return "这台手机上没找到叫「" + name + "」的应用。";
        if (pkg.equals(c.getPackageName())) {
            return "这是控制台自己，关掉它小智就联系不上这台手机了，所以没有关。";
        }
        String label = appLabel(c, pkg);
        boolean fg = pkg.equals(Wx.foregroundPkg());
        if (fg) {
            Wx.home();
            sleep(700);
        }
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            am.killBackgroundProcesses(pkg);
            return fg ? "已经退出「" + label + "」并回到桌面，后台进程也一并清理了。"
                      : "已经清理「" + label + "」的后台进程。";
        } catch (Throwable e) {
            return fg ? "已经回到桌面，「" + label + "」退到了后台，但这台手机不允许清理它的进程。"
                      : "没能关闭「" + label + "」：这台手机不允许应用清理别人的进程。"
                        + "请让用户从最近任务里往上划掉它。";
        }
    }

    /** 回到桌面。优先用无障碍的 HOME，失败再交给系统桌面启动。 */
    private static String goHome(Context c) {
        if (Wx.home()) return "已经回到桌面。";
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_HOME);
        if (Launch.go(c, i)) return "已经回到桌面。";
        return "没能回到桌面。请让用户到「小智MCP控制台」→ 设置 → 后台保活 里打开「后台弹出界面」，再试一次。";
    }

    private static String appLabel(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable e) {
            return pkg;
        }
    }

    /**
     * 手电筒的坑比看上去多：不能盲用 cameras[0]（有些机器第 0 个是没闪光灯的前摄），
     * 有的 ROM 调完之后不报错但灯没亮，后台调用还可能被系统挡。所以这里：
     * 挑真正有闪光灯的摄像头 → 失败换下一个 → 用状态回调确认到底亮没亮 → 再重试一次。
     */
    private static String flashlight(Context c, boolean on) {
        if (Build.VERSION.SDK_INT < 23) return "这台手机的系统版本太低，没法用代码开关手电筒。";
        if (!Perms.has(c, "android.permission.CAMERA")) throw new Denied("手电筒", "android.permission.CAMERA");
        CameraManager cm;
        try {
            cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        } catch (Throwable e) {
            cm = null;
        }
        if (cm == null) return "这台手机没有相机服务，打不开手电筒。";

        String err = "";
        for (String id : torchCameras(cm)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    cm.setTorchMode(id, on);
                    Boolean real = readTorch(cm, id, 1200);
                    if (real == null || real.booleanValue() == on) {
                        torchId = id;
                        return on ? "这台手机的手电筒已经打开。" : "手电筒已经关闭。";
                    }
                    err = "系统没有真正" + (on ? "点亮" : "关掉") + "它";
                } catch (Throwable e) {
                    err = TextUtils.isEmpty(e.getMessage()) ? e.getClass().getSimpleName() : e.getMessage();
                    if (e instanceof SecurityException) break;
                }
                if (attempt == 0) sleep(300);
            }
        }
        return "手电筒没能打开（" + err + "）。常见原因：相机正被别的应用占着（相机、扫码、直播、视频通话），"
                + "或者系统限制了后台调用相机。关掉占用相机的应用再让我试一次；"
                + "如果还是不行，到「小智MCP控制台」→ 设置 → 后台保活 里把「后台弹出界面」打开。";
    }

    /** 优先用上次成功过的，其次挑真正带闪光灯的摄像头，最后才退回全部摄像头。 */
    private static String[] torchCameras(CameraManager cm) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (!TextUtils.isEmpty(torchId)) out.add(torchId);
        try {
            for (String id : cm.getCameraIdList()) {
                try {
                    CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                    Boolean flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (flash != null && flash.booleanValue()) out.add(id);
                } catch (Throwable ignored) {}
            }
            for (String id : cm.getCameraIdList()) out.add(id);
        } catch (Throwable ignored) {}
        return out.toArray(new String[0]);
    }

    /** 注册一次闪光灯状态回调，确认系统到底有没有真的亮/灭。null 表示拿不到状态。 */
    private static Boolean readTorch(CameraManager cm, final String id, long waitMs) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final boolean[] val = new boolean[1];
        final boolean[] got = new boolean[1];
        CameraManager.TorchCallback cb = new CameraManager.TorchCallback() {
            @Override public void onTorchModeChanged(String cameraId, boolean enabled) {
                if (id.equals(cameraId)) { val[0] = enabled; got[0] = true; latch.countDown(); }
            }

            @Override public void onTorchModeUnavailable(String cameraId) {
                if (id.equals(cameraId)) { got[0] = false; latch.countDown(); }
            }
        };
        try {
            cm.registerTorchCallback(cb, new Handler(Looper.getMainLooper()));
            latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        } finally {
            try { cm.unregisterTorchCallback(cb); } catch (Throwable ignored) {}
        }
        return got[0] ? Boolean.valueOf(val[0]) : null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    // 应用索引缓存：装了几百个应用时逐个查标签很慢，进程内缓存 3 分钟
    private static volatile java.util.Map<String, String> appIdx;
    private static volatile long appIdxAt;

    /** 应用名 → 包名，容忍「微信」「微信 app」「wechat」这类写法。 */
    private static String findPkg(Context c, String name) {
        String q = name == null ? "" : name.trim();
        if (q.isEmpty()) return null;
        // 直接给了包名（带点、没有空格）就先按包名找
        if (q.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+){2,}")) {
            try {
                c.getPackageManager().getPackageInfo(q, 0);
                return q;
            } catch (Throwable ignored) {}
        }
        String hit = matchPkg(c, q);
        if (hit != null) return hit;
        String s = q.replaceAll("(?i)\\s*(app|应用)$", "").trim();
        if (!s.isEmpty() && !s.equals(q)) {
            hit = matchPkg(c, s);
            if (hit != null) return hit;
        }
        // 缓存可能是刚装应用之前的旧表：清掉重扫一次再找
        appIdx = null;
        appIdxAt = 0;
        hit = matchPkg(c, s.isEmpty() ? q : s);
        if (hit != null) return hit;
        return matchPkg(c, q);
    }

    private static String matchPkg(Context c, String q) {
        PackageManager pm = c.getPackageManager();
        java.util.Map<String, String> idx = appIdx;
        if (idx == null || System.currentTimeMillis() - appIdxAt > 180000L) {
            idx = new java.util.LinkedHashMap<>();
            try {
                for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                    String label = pm.getApplicationLabel(ai).toString();
                    if (!idx.containsKey(label)) idx.put(label, ai.packageName);
                }
            } catch (Throwable ignored) {}
            appIdx = idx;
            appIdxAt = System.currentTimeMillis();
        }
        String ql = q.toLowerCase(Locale.ROOT);
        String contains = null;
        for (java.util.Map.Entry<String, String> e : idx.entrySet()) {
            if (e.getKey().equalsIgnoreCase(q)) return e.getValue();
            if (contains == null && e.getKey().toLowerCase(Locale.ROOT).contains(ql)) contains = e.getValue();
        }
        if (contains != null) return contains;
        for (java.util.Map.Entry<String, String> e : idx.entrySet()) {
            if (e.getValue().toLowerCase(Locale.ROOT).contains(ql)) return e.getValue();
        }
        return null;
    }

    // ============================ 设备状态 ============================

    private static String status(Context c) {
        StringBuilder sb = new StringBuilder();
        BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
        int pct = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        sb.append("电量 ").append(pct).append("%");
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        sb.append("，媒体音量 ").append(am.getStreamVolume(AudioManager.STREAM_MUSIC))
          .append("/").append(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        sb.append("，机型 ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL);
        TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
        String op = tm == null ? "" : tm.getNetworkOperatorName();
        if (!TextUtils.isEmpty(op)) sb.append("，运营商 ").append(op);
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        sb.append("，无线网").append(wm != null && wm.isWifiEnabled() ? "已开启" : "未开启");
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm != null) sb.append("，屏幕").append(pm.isInteractive() ? "亮着" : "熄灭");
        if (mp != null && mp.isPlaying()) sb.append("，正在播放 ").append(playing);
        if (Dy.isRunning()) sb.append("，抖音弹幕监听中（").append(Dy.roomLabel()).append("）");
        return sb.toString();
    }

    // ============================ 联网搜索 ============================
    //
    // 目标是「像豆包那样，一句人话把答案说清」，不是把搜索结果念一遍。
    // 两步：
    //   ① 找资料：百度百科词条摘要最像人话（科普、概念、产品、人物都准），优先用它；
    //      没有就取神马（m.sm.cn）搜索结果里的摘要 —— 神马给的是真结果，
    //      必应 RSS 早就不能用了：搜「华为充电宝型号」它只会返回「华为官网」那一串，
    //      念出来就是一堆广告和官网，这正是之前被吐槽的原因。
    //   ② 说人话：把资料丢给一个免密钥的远端小模型，让它按口语复述两句；
    //      不通（限流/超时）就退回本地拼句，绝不让用户干等。

    /** 一条搜索结果：标题、原文链接、摘要。 */
    private static final class Hit {
        String title = "", url = "", desc = "";
    }

    /** 导购/商城站：正文基本都是「价格、图片、立即购买」，排到最后，能不用就不用。 */
    private static final String[] SHOP_DOMAINS = {
            "jd.com", "taobao.com", "tmall.com", "pinduoduo.com", "yangkeduo.com",
            "suning.com", "vip.com", "dangdang.com", "1688.com", "zol.com.cn", "smzdm.com"
    };

    /** 网页模板句、导购话术：念出来对用户没用，直接丢掉。 */
    private static final String[] BAD = {
            "网上购物商城", "为您选购", "欢迎选购", "品质保证", "价格、参数、图片", "价格，参数，图片",
            "购物商城", "立即购买", "加入购物车", "领券", "包邮", "秒杀", "促销", "优惠券", "抢购",
            "点击", "扫码", "下载APP", "下载客户端", "关注公众号", "版权所有", "未经授权", "转载",
            "责任编辑", "相关搜索", "查看更多", "上一页", "下一页", "热门推荐", "猜你喜欢",
            "登录", "注册", "网站地图", "关于我们", "联系方式", "官方微信",
            "本文", "用户可根据", "轻松解决", "希望对", "以上就是", "综上所述", "值得一提",
            "总的来说", "可以看到", "如下", "详见", "原文", "评论区"
    };

    private static String search(Context c, JSONObject a) {
        String q = a.optString("query", "").trim();
        if (q.isEmpty()) return "要搜什么？";
        synchronized (ANS) {
            String hit = ANS.get(q);
            if (hit != null) {
                android.util.Log.i("WXTEST", "搜索命中缓存：" + q);
                return hit;
            }
        }
        long t0 = System.currentTimeMillis();
        boolean fresh = needFresh(q);       // 要现查的（价格、型号、新闻、天气）
        boolean concept = conceptLike(q);   // 讲道理的（为什么、是什么、原理）

        // 天气单独走一条：现成的天气接口比「搜索天气」准得多，也快得多
        if (q.matches(".*(天气|气温|多少度|几度|热不热|冷不冷|下雨|下雪|温度).*")) {
            String w = weather(q);
            if (!w.isEmpty()) {
                synchronized (ANS) { ANS.put(q, w); }
                android.util.Log.i("WXTEST", "天气作答 " + (System.currentTimeMillis() - t0) + "ms");
                return w;
            }
        }

        String out = "";

        // A. 「为什么」「是什么」这种讲道理的问题，模型自己就知道，
        //    不用先去翻一堆网页（翻出来的还常是广告）。直接让它用大白话答。
        if (concept && !fresh && System.currentTimeMillis() >= llmBlockedUntil) {
            out = llmSay(q, "");
            android.util.Log.i("WXTEST", "直接作答 " + (System.currentTimeMillis() - t0) + "ms");
        }

        // B. 其余情况（产品、价格、新闻、模型答不上来的）：先找资料，再让它照着资料说。
        //    型号/价格这类要最新的：搜索词带上年份，让引擎优先把今年的新款排上来。
        String fact = "";
        List<Hit> hits = null;
        if (out.isEmpty()) {
            java.util.concurrent.Future<String> fFact = POOL.submit(() -> baikeAnswer(q));
            final String sq = fresh ? freshQuery(q) : q;
            java.util.concurrent.Future<List<Hit>> fHits = POOL.submit(() -> smHits(sq));
            try { fact = fFact.get(5, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) {}
            try { hits = fHits.get(5, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) {}
            if (fact == null) fact = "";
            if (fact.isEmpty() && hits != null) {
                for (int i = 0; i < Math.min(4, hits.size()); i++) {
                    String name = lemmaName(hits.get(i).title);
                    if (name.isEmpty()) continue;
                    String abs = baikeAbstract(name);
                    if (abs.length() >= 60 && related(abs, q)) { fact = abs; break; }
                }
            }
            android.util.Log.i("WXTEST", "查资料 " + (System.currentTimeMillis() - t0) + "ms 百科="
                    + fact.length() + " 结果=" + (hits == null ? -1 : hits.size()));
            out = llmSay(q, context(q, fact, hits));
            if (!out.isEmpty()) android.util.Log.i("WXTEST", "照资料作答 " + (System.currentTimeMillis() - t0) + "ms");
        }

        // C. 远端模型不通（限流/没网）：只能用本地素材拼一句，宁可短、不要胡说。
        if (out.isEmpty()) {
            if (!fact.isEmpty()) {
                out = firstN(fact, 2);
            } else if (hits != null) {
                String body = strongAnswer(q, hits);
                out = body.isEmpty()
                        ? "这次没查到「" + q + "」能讲清楚的说法。可以让用户换个更具体的问法，我再去查。"
                        : body;
            } else {
                out = "这次没查到「" + q + "」的资料，网络可能不通。可以让用户换个说法，或者说清想问哪一点，我再查一次。";
            }
            android.util.Log.i("WXTEST", "本地作答 " + (System.currentTimeMillis() - t0) + "ms");
        }

        synchronized (ANS) { ANS.put(q, out); }
        return out;
    }

    /**
     * 天气：问「今天北京天气怎么样」时，搜网页搜出来的全是天气站点的页面标题，
     * 念不出温度。直接问一个免费天气接口，一句话就能说明白。
     */
    private static String weather(String q) {
        String city = cityOf(q);
        if (city.isEmpty()) return "";
        String js = fetch("https://wttr.in/" + URLEncoder.encode(city) + "?format=j1&lang=zh", 4000, 6000);
        if (js == null || !js.startsWith("{")) return "";
        try {
            JSONObject o = new JSONObject(js);
            JSONArray cur = o.optJSONArray("current_condition");
            if (cur == null || cur.length() == 0) return "";
            JSONObject c = cur.getJSONObject(0);
            String desc = langOf(c);
            String temp = c.optString("temp_C", "");
            String feel = c.optString("FeelsLikeC", "");
            String hum = c.optString("humidity", "");
            String wind = c.optString("windspeedKmph", "");
            String dir = c.optString("winddir16Point", "");
            StringBuilder sb = new StringBuilder();
            sb.append(city).append("现在");
            if (!desc.isEmpty()) sb.append(desc).append("，");
            if (!temp.isEmpty()) sb.append("气温 ").append(temp).append(" 度，");
            if (!feel.isEmpty() && !feel.equals(temp)) sb.append("体感 ").append(feel).append(" 度，");
            if (!hum.isEmpty()) sb.append("湿度 ").append(hum).append("%，");
            if (!wind.isEmpty()) sb.append(windDesc(dir)).append(" ").append(wind).append(" 公里每小时，");
            String s = sb.toString().replaceAll("[，,]$", "");
            JSONArray days = o.optJSONArray("weather");
            if (days != null && days.length() > 0) {
                JSONObject d = days.getJSONObject(0);
                String hi = d.optString("maxtempC", "");
                String lo = d.optString("mintempC", "");
                if (!hi.isEmpty() && !lo.isEmpty()) {
                    s = s + "。今天最高 " + hi + " 度，最低 " + lo + " 度";
                }
            }
            if (!s.endsWith("。")) s = s + "。";
            return s;
        } catch (Throwable e) {
            return "";
        }
    }

    /** wttr.in 的中文描述在这个字段里；没有就退回英文。 */
    private static String langOf(JSONObject c) {
        try {
            JSONArray zh = c.optJSONArray("lang_zh");
            if (zh != null && zh.length() > 0) {
                String v = zh.getJSONObject(0).optString("value", "");
                if (!v.isEmpty() && !v.matches("[A-Za-z ,.\\-]+")) return v;
            }
            JSONArray wd = c.optJSONArray("weatherDesc");
            if (wd != null && wd.length() > 0) return zhWeather(wd.getJSONObject(0).optString("value", ""));
        } catch (Throwable ignored) {}
        return "";
    }

    /** 接口只给英文天气描述（Moderate snow 之类），念出来不能给用户听洋文。 */
    private static String zhWeather(String en) {
        if (en == null) return "";
        String s = en.toLowerCase(Locale.ROOT);
        String[][] map = {
                {"blizzard", "暴雪"}, {"heavy snow", "大雪"}, {"moderate snow", "中雪"},
                {"light snow", "小雪"}, {"snow", "雪"}, {"thundery", "可能有雷阵雨"},
                {"heavy rain", "大雨"}, {"moderate rain", "中雨"}, {"light rain", "小雨"},
                {"drizzle", "毛毛雨"}, {"sleet", "雨夹雪"}, {"freezing", "冻雨"},
                {"rain", "雨"}, {"fog", "雾"}, {"mist", "薄雾"}, {"haze", "霾"},
                {"partly cloudy", "多云"}, {"cloudy", "阴"}, {"overcast", "阴"},
                {"sunny", "晴"}, {"clear", "晴"}
        };
        for (String[] kv : map) if (s.contains(kv[0])) return kv[1];
        return en;
    }

    private static String windDesc(String dir) {
        if (dir == null || dir.isEmpty()) return "风速";
        String[][] map = {
                {"NNE", "东北偏北"}, {"ENE", "东北偏东"}, {"ESE", "东南偏东"},
                {"SSE", "东南偏南"}, {"SSW", "西南偏南"}, {"WSW", "西南偏西"},
                {"WNW", "西北偏西"}, {"NNW", "西北偏北"}, {"NE", "东北"},
                {"SE", "东南"}, {"SW", "西南"}, {"NW", "西北"},
                {"N", "北"}, {"E", "东"}, {"S", "南"}, {"W", "西"}
        };
        String d = dir.toUpperCase(Locale.ROOT);
        for (String[] kv : map) if (d.equals(kv[0])) return kv[1] + "风";
        return "风";
    }

    /** 从「今天北京天气怎么样」里抠出城市名。抠不出干净的就不用这条路。 */
    private static String cityOf(String q) {
        String s = q.replaceAll("(今天|明天|后天|现在|这两天|最近|本周|周末|这边|那边|当地|的|"
                + "天气|气温|温度|多少度|几度|怎么样|如何|下雨|下雪|下雨吗|冷不冷|热不热|"
                + "穿什么|用不用|带伞|请问|查一下|问一下|一下|呢|吗|啊|呀|看看)", " ");
        s = s.replaceAll("[\\s，。？！、,.?!:：；;]+", "").trim();
        if (s.length() < 2 || s.length() > 8) return "";
        if (!s.matches("[\\u4e00-\\u9fa5]+")) return "";
        return s;
    }

    /** 要现查的话题：价格、型号、发布、新闻、天气这类，模型脑子里没有最新值。 */
    private static boolean needFresh(String q) {
        return q.matches(".*(最新|今天|现在|今年|昨天|本周|本月|价格|多少钱|几块|型号|发布|上市|开售|"
                + "新闻|销量|排名|几点|天气|气温|股价|汇率|政策|多少|哪几款|有哪些款|参数|配置|规格|新款|"
                + "哪款|哪一代|第几代|新出|出了没有|出了吗).*");
    }

    /**
     * 型号/价格/发布这类要最新的：给搜索词带上当前年份，让引擎把今年的新内容排到前面。
     * 问「XX手环最新型号」不带年份，搜回来常常是上一代的老文章；带上年份就基本是新款。
     * 用户自己已经写了年份的就不重复加。天气走的是单独接口，不会进到这里。
     */
    private static String freshQuery(String q) {
        if (q.matches(".*(20\\d{2}|19\\d{2}).*")) return q;
        int y = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
        return q + " " + y;
    }

    /** 讲道理的话题：为什么、是什么、原理、区别…… 这类靠常识就能答好。 */
    private static boolean conceptLike(String q) {
        return q.matches(".*(为什么|为何|是什么|什么是|原理|区别|差别|怎么用|如何|原因|含义|意思|介绍|科普).*");
    }

    /**
     * 本地兜底：只认「标题或摘要真的回答了这个问题」的那一条。
     * 以前只要出现一个关键词就拿来念，于是问「天为什么是蓝的」能念出「临界乳光」——
     * 答非所问比答不上来更糟。
     */
    private static String strongAnswer(String q, List<Hit> hits) {
        String best = "";
        int bestScore = 0;
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            String t = tidy(h.title), d = tidy(h.desc);
            if (d.length() < 24) continue;
            if (onList(h.url, SHOP_DOMAINS) || shopTitle(t)) continue;
            // 搜索排名很重要：神马把天气卡片排在第一条，排后面的往往是无关文章
            int sc = hitCount(t, q) * 3 + hitCount(d, q) + Math.max(0, 6 - i);
            if (sc > bestScore) { bestScore = sc; best = d; }
        }
        if (bestScore < 4 || best.isEmpty()) return "";
        return firstN(best, 2);
    }

    /**
     * 只取最前面两三句。
     * 搜索摘要经常是「天气卡片 + 别的文章标题 + 另一段正文」拼在一起的，
     * 整段念出来就是「白天晴……早晚.13、稻城亚丁景区的天气怎么样」这种鬼话，
     * 掐掉后面的尾巴反而最干净。
     */
    private static String firstN(String s, int n) {
        List<String> ss = splitSentences(tidy(s));
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (String x : ss) {
            if (x.length() < 8) continue;
            if (x.contains("天气怎么样") || x.contains("？") && x.contains("什么")) continue;
            if (sb.length() + x.length() > 150) break;
            sb.append(x);
            if (++used >= n) break;
        }
        return sb.length() == 0 ? trimSay(s, 120) : trimSay(sb.toString(), 150);
    }

    private static int hitCount(String s, String q) {
        int n = 0;
        for (String t : terms(q)) if (s.contains(t)) n++;
        return n;
    }

    /** 查询结果缓存：同一句话反复问不该反复联网。 */
    private static final java.util.Map<String, String> ANS =
            new java.util.LinkedHashMap<String, String>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, String> e) {
                    return size() > 8;
                }
            };

    private static final java.util.concurrent.ExecutorService POOL =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "web-search");
                t.setDaemon(true);
                return t;
            });

    /** 导购标题：念出来对用户没用，直接跳过。 */
    private static final String[] SHOP_TITLE = {
            "淘宝", "天猫", "京东", "拼多多", "热卖", "旗舰店", "领券", "秒杀", "促销", "优惠券", "包邮"
    };

    /** 远端小模型被限流到什么时候（毫秒时间戳）；限流期间直接本地拼，不白等。 */
    private static volatile long llmBlockedUntil = 0L;

    // ---------------- ① 找资料 ----------------

    /** 百科取词条原话。先按原问题找，找不到再剔掉「请问/什么是/为什么」这类词找一次。 */
    private static String baikeAnswer(String q) {
        String abs = baikeAbstract(q);
        if (abs.length() >= 60 && related(abs, q)) return abs;
        String key = coreWord(q);
        if (!key.isEmpty() && !key.equals(q)) {
            abs = baikeAbstract(key);
            if (abs.length() >= 60 && related(abs, q)) return abs;
        }
        return "";
    }

    /** 去掉问句里的客套话，留下真正的词条名。 */
    private static String coreWord(String q) {
        String s = q.replaceAll("(请问|帮我|帮忙|麻烦|查一?下|查询|搜索一下|搜一下|搜搜|告诉我|介绍一下|讲一下|"
                + "是什么|什么是|为什么|怎么样|怎么|如何|多少|哪些|哪个|哪种|吗|呢|呀|啊|？|\\?)", " ");
        s = s.replaceAll("[\\s，。？！、,.?!:：；;]+", "").trim();
        return s;
    }

    /** 百度百科词条卡片接口：返回词条摘要原话，查不到返回空。 */
    private static String baikeAbstract(String key) {
        if (key == null) return "";
        String k = key.trim();
        if (k.isEmpty()) return "";
        String url = "https://baike.baidu.com/api/openapi/BaikeLemmaCardApi?scope=103&format=json&appid=379020&bk_length=600&bk_key="
                + URLEncoder.encode(k);
        String js = fetch(url, 4000, 6000);
        if (js == null || !js.startsWith("{")) return "";
        try {
            JSONObject o = new JSONObject(js);
            String title = o.optString("title", "");
            String abs = o.optString("abstract", "");
            if (abs.isEmpty()) return "";
            // 词条名跟问题完全不沾边（接口会做模糊匹配）就别用，免得答非所问
            if (!title.isEmpty() && !related(title, k) && !related(abs, k)) return "";
            return tidy(abs);
        } catch (Throwable e) {
            return "";
        }
    }

    /** 神马搜索结果：真正的网页结果 + 摘要，比必应 RSS 靠谱得多。 */
    private static List<Hit> smHits(String q) {
        String html = fetch("https://m.sm.cn/s?q=" + URLEncoder.encode(q), 5000, 8000);
        if (html == null || html.length() < 2000) return bingHits(q);
        List<Hit> out = new ArrayList<>();
        try {
            Matcher t = Pattern.compile("(?is)class=\"qk-title-text[^\"]*\"[^>]*>(.*?)</div>").matcher(html);
            while (t.find() && out.size() < 12) {
                String title = clean(t.group(1));
                if (title.length() < 4 || shopTitle(title)) continue;
                int to = Math.min(html.length(), t.end() + 4000);
                String seg = html.substring(t.end(), to);
                Matcher p = Pattern.compile("(?is)class=\"qk-paragraph-text[^\"]*\"[^>]*>(.*?)</div>").matcher(seg);
                String desc = p.find() ? clean(p.group(1)) : "";
                Hit h = new Hit();
                h.title = title;
                h.desc = desc;
                h.url = preUrl(html.substring(Math.max(0, t.start() - 3000), t.start()));
                out.add(h);
            }
        } catch (Throwable e) {
            return out.isEmpty() ? bingHits(q) : out;
        }
        if (out.isEmpty()) return bingHits(q);
        return out;
    }

    /** 卡片里 data-log 的 ext 段带着真实目标地址（nu:<urlencoded>），取离标题最近的那一个。 */
    private static String preUrl(String pre) {
        try {
            Matcher m = Pattern.compile("nu:(https?%3A[^\"&\\s]+)").matcher(pre);
            String last = "";
            while (m.find()) last = m.group(1);
            return last.isEmpty() ? "" : java.net.URLDecoder.decode(last, "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }

    private static boolean shopTitle(String title) {
        for (String s : SHOP_TITLE) if (title.contains(s)) return true;
        return false;
    }

    /** 从「华为100W移动电源-百度百科」这种卡片标题里取出词条名。 */
    private static String lemmaName(String title) {
        if (title == null || !title.contains("百科")) return "";
        String t = title.replaceAll("[-—|].*$", "")
                .replaceAll("(百度百科|快懂百科|维基百科|搜狗百科|360百科)$", "").trim();
        return t.length() >= 2 && t.length() <= 30 ? t : "";
    }

    /** 神马不通时退回必应 RSS：结果差，但总比没有强。 */
    private static List<Hit> bingHits(String q) {
        String xml = fetch("https://cn.bing.com/search?format=rss&q=" + URLEncoder.encode(q), 5000, 7000);
        if (xml == null || !xml.contains("<item")) return null;
        List<Hit> h = parseRssHits(xml);
        return h.isEmpty() ? null : h;
    }

    /** 给远端模型看的资料：百科原话打头，再补几条搜索结果里真正沾边的摘要。 */
    private static String context(String q, String fact, List<Hit> hits) {
        StringBuilder sb = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (!fact.isEmpty()) {
            sb.append("① ").append(cut(fact, 320)).append('\n');
            seen.add(key14(fact));
        }
        int n = 1;
        if (hits != null) {
            for (Hit h : hits) {
                if (n >= 5) break;
                String d = tidy(h.desc);
                if (d.length() < 24) continue;
                for (String b : BAD) if (d.contains(b)) { d = ""; break; }
                if (d.isEmpty()) continue;
                if (!related(d, q) && !related(h.title, q)) continue;
                if (!seen.add(key14(d))) continue;
                sb.append(num(n + 1)).append(' ').append(cut(d, 220)).append('\n');
                n++;
            }
        }
        return sb.toString().trim();
    }

    private static String num(int i) {
        String[] all = {"①", "②", "③", "④", "⑤", "⑥"};
        return i >= 1 && i <= all.length ? all[i - 1] : (i + "");
    }

    private static String key14(String s) {
        String k = s.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9]", "");
        return k.length() > 14 ? k.substring(0, 14) : k;
    }

    private static String cut(String s, int n) {
        String t = tidy(s);
        if (t.length() <= n) return t;
        int p = -1;
        for (int i = 0; i < n; i++) {
            char ch = t.charAt(i);
            if (ch == '。' || ch == '；' || ch == '，' || ch == '！' || ch == '？') p = i;
        }
        return p > n / 2 ? t.substring(0, p + 1) : t.substring(0, n) + "…";
    }

    /** 只去掉奇怪的空白和括号角标，不动正文。 */
    private static String tidy(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\[［]\\d{1,3}[\\]］]", "")
                .replaceAll("\\s+", " ")
                .replace("()", "")
                .trim();
    }

    /** 念给人听的那两句话：别太长，别带网址，结尾一定落在句号上。 */
    private static String trimSay(String s, int n) {
        String t = tidy(s).replaceAll("(?i)https?://\\S+", "").trim();
        if (t.length() > n) {
            int end = -1;
            for (int i = Math.min(n, t.length() - 1); i >= Math.max(20, n / 3); i--) {
                char c = t.charAt(i);
                if (c == '。' || c == '！' || c == '？') { end = i; break; }
            }
            t = end > 0 ? t.substring(0, end + 1) : t.substring(0, n);
        }
        if (t.endsWith("…")) t = t.substring(0, t.length() - 1);
        t = t.replaceAll("[.·\\s]+$", "").trim();
        if (!t.isEmpty() && "。！？".indexOf(t.charAt(t.length() - 1)) < 0) t = t + "。";
        return t;
    }

    // ---------------- ② 说人话 ----------------

    /**
     * 把资料交给远端小模型，按口语复述成 2～3 句。
     * 失败（限流、超时、没网）一律返回空串，让调用方退回本地拼句 —— 用户不该为这个多等。
     */
    private static String llmSay(String q, String ctx) {
        if (System.currentTimeMillis() < llmBlockedUntil) return "";
        boolean grounded = ctx != null && ctx.trim().length() >= 20;
        String today = new java.text.SimpleDateFormat("yyyy年M月", Locale.CHINA)
                .format(new java.util.Date());
        try {
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", grounded
                    ? "你是用户手机里的语音助理，用户是用嘴在问。只用两三句大白话把答案说清楚，"
                      + "像豆包那样自然，别念网址、别分点、别说“据资料”“以下是”。"
                      + "回答里不要出现“资料”“信息”“你提供的”这类字眼，直接说事情本身。资料里没有的就别提，宁少不多。"
                      + "现在是" + today + "。资料里如果新旧说法并存（比如老款和新款、旧价和新价），"
                      + "优先采用最新的那条来回答；问的是型号/新款，就答最新在售的那一代。"
                    : "你是用户手机里的语音助理，用户是用嘴在问。用两三句大白话回答，像豆包那样自然，"
                      + "别分点、别说“作为AI”。现在是" + today + "。"
                      + "答不出来、或者这是你不知道的最新消息（新款、价格、新闻），就直接说不知道，绝对不要编。");
            JSONObject usr = new JSONObject();
            usr.put("role", "user");
            usr.put("content", grounded ? ("资料：\n" + ctx + "\n\n问题：" + q) : ("问题：" + q));
            JSONArray msgs = new JSONArray();
            msgs.put(sys);
            msgs.put(usr);
            JSONObject body = new JSONObject();
            body.put("model", "openai");
            body.put("messages", msgs);
            body.put("max_tokens", 300);
            String r = post("https://text.pollinations.ai/openai", body.toString(), 9000);
            if (r == null || r.isEmpty()) return "";
            int nl = r.indexOf('\n');
            if (nl < 0) return "";
            int code = 200;
            try { code = Integer.parseInt(r.substring(0, nl).trim()); } catch (Throwable ignored) {}
            String js = r.substring(nl + 1).trim();
            if (code >= 400 || js.startsWith("{\"status\"")) {
                int wait = retryAfter(js);
                llmBlockedUntil = System.currentTimeMillis() + Math.max(15000, wait);
                android.util.Log.i("WXTEST", "远端模型不可用 " + code + "，退回本地");
                return "";
            }
            JSONObject o = new JSONObject(js);
            JSONArray ch = o.optJSONArray("choices");
            if (ch == null || ch.length() == 0) return "";
            JSONObject m = ch.getJSONObject(0).optJSONObject("message");
            String s = m == null ? "" : m.optString("content", "");
            s = s.replaceAll("(?i)https?://\\S+", "")
                 .replaceAll("(根据|依据|按照)(以上|上述)?(资料|信息|内容)[，,：:]?", "")
                 .replaceAll("(资料里?|资料中|信息里?|信息中)(的)?(提到|显示|说|指出|介绍)(了)?[，,：:]?", "")
                 .replaceAll("^(你|您)(提供|给出|发来)的(信息|资料|内容)[里中]?[，,：:]?", "")
                 .replaceAll("^(你|您)?提供的?[，,：:]?", "")
                 .replaceAll("^[，,。；;：:\\s]+", "")
                 .replaceAll("\\s+", " ").trim();
            if (s.length() < 10) return "";
            return s;
        } catch (Throwable e) {
            android.util.Log.i("WXTEST", "远端模型调用失败：" + e);
            return "";
        }
    }

    /** 从限流报文里读出「还有几秒」，读不到就按 45 秒算。 */
    private static int retryAfter(String js) {
        try {
            Matcher m = Pattern.compile("(?i)retry after\\s*(\\d+)\\s*s").matcher(js);
            if (m.find()) return Integer.parseInt(m.group(1)) * 1000 + 800;
        } catch (Throwable ignored) {}
        return 45000;
    }

    /**
     * POST 一段 JSON，返回「HTTP 码 + 换行 + 响应体」。
     * 一定要把错误码也带回来：远端是用 402 告诉我们「限流了」，不是网络故障。
     */
    private static String post(String url, String body, int readMs) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(6000);
            con.setReadTimeout(readMs);
            con.setRequestMethod("POST");
            con.setDoOutput(true);
            con.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            con.setRequestProperty("Accept", "application/json");
            con.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36");
            java.io.OutputStream o = con.getOutputStream();
            o.write(body.getBytes("UTF-8"));
            o.flush();
            o.close();
            int code = con.getResponseCode();
            java.io.InputStream in;
            try {
                in = code >= 400 ? con.getErrorStream() : con.getInputStream();
            } catch (Throwable e) {
                in = null;
            }
            if (in == null) return code + "\n";
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 400000) bo.write(buf, 0, n);
            in.close();
            return code + "\n" + new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            return null;
        } finally {
            if (con != null) con.disconnect();
        }
    }


    /**
     * 把搜索结果压成一段答案：
     * 先抓最靠谱的一两条正文页取句子，正文不够再用搜索摘要补，都没有就直接念前两条摘要。
     */
    private static String answerBody(String q, List<Hit> good) {
        List<String> picked = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // ① 最相关那一条用「标题：摘要」打头 —— 读出来就是一句完整的介绍，
        //    比东拼西凑的句子通顺得多
        boolean led = false;
        Hit firstGood = null;
        for (Hit h : good) {
            if (onList(h.url, SHOP_DOMAINS)) continue;
            if (firstGood == null && h.desc.length() >= 24 && h.title.length() >= 4) firstGood = h;
            String title = h.title.replaceAll("[|｜\\-—].*$", "").trim();
            if (title.length() < 4 || title.length() > 46) continue;
            if (!related(title, q) || !related(h.desc, q) || h.desc.length() < 24) continue;
            // 摘要本身常以标题开头，别念两遍
            String head = title.replaceAll("[（(].*$", "").trim();
            boolean same = head.length() >= 6 && h.desc.startsWith(head);
            add(picked, seen, same ? h.desc : title + "：" + h.desc);
            led = true;
            break;
        }
        // 问句类（「天为什么是蓝色的」）关键词对不上时，直接信引擎排名第一条：
        // 它一般就是专门回答这个问题的文章，比按字面匹配抓到的百科词条靠谱
        if (!led && questionLike(q) && firstGood != null) {
            String title = firstGood.title.replaceAll("[|｜\\-—].*$", "").trim();
            String head = title.replaceAll("[（(].*$", "").trim();
            boolean same = head.length() >= 6 && firstGood.desc.startsWith(head);
            add(picked, seen, same ? firstGood.desc : title + "：" + firstGood.desc);
            led = true;
            android.util.Log.i("WXTEST", "问句：用第一条结果作答 " + firstGood.url);
        }
        if (!led) {
            for (int i = 0; i < Math.min(3, good.size()) && picked.size() < 2; i++) {
                Hit h = good.get(i);
                if (onList(h.url, SHOP_DOMAINS)) continue;
                if (h.desc.length() < 30 || h.desc.length() > 180) continue;
                if (!related(h.desc, q)) continue;
                add(picked, seen, h.desc);
            }
        }
        // ② 再打开最靠谱的一两个页面取正文，补上具体参数、原因这些细节。
        //    总共最多 3 句：答案是念给人听的，长了记不住。
        for (int i = 0; i < Math.min(2, good.size()) && picked.size() < 3; i++) {
            String page = pageText(good.get(i).url);
            if (page.isEmpty()) continue;
            for (String s : pick(page, q, 3 - picked.size())) add(picked, seen, s);
        }
        // ③ 摘要和正文都没拿到（页面 403、摘要太长被判掉），就把第一条结果的标题+摘要
        //    截短了直接用：答得糙一点，也好过答不上来
        if (picked.isEmpty() && !good.isEmpty()) {
            // 优先挑「真的沾边」的那条，别拿一个同名的百科词条糊弄用户
            Hit h = good.get(0);
            for (Hit x : good) if (related(x.title, q) || related(x.desc, q)) { h = x; break; }
            String t = h.title.replaceAll("[|｜\\-—].*$", "").trim();
            String d = h.desc;
            if (d.length() > 200) d = d.substring(0, 200);
            String raw = d.isEmpty() ? t : (d.startsWith(t) ? d : t + "：" + d);
            if (!raw.trim().isEmpty()) picked.add(raw.trim());
        }
        StringBuilder sb = new StringBuilder();
        for (String s : picked) {
            if (sb.length() > 0 && sb.length() + s.length() > 360) break;
            sb.append(s);
            char last = s.charAt(s.length() - 1);
            if (last != '。' && last != '！' && last != '？') sb.append('。');
        }
        return sb.toString().trim();
    }

    /** 这句摘要是不是真的在说用户问的东西（至少命中一个关键词）。 */
    private static boolean related(String s, String q) {
        for (String t : terms(q)) if (s.contains(t)) return true;
        return false;
    }

    /** 收一句进答案：去空白、去开头标点、去重复（比前 14 个字）。 */
    private static void add(List<String> out, java.util.Set<String> seen, String s) {
        if (s == null) return;
        String t = s.replaceAll("\\s+", " ").trim();
        while (t.length() > 0 && "，。、；：,.;: ".indexOf(t.charAt(0)) >= 0) t = t.substring(1).trim();
        if (t.length() < 12 || t.length() > 220) return;
        for (String b : BAD) if (t.contains(b)) return;
        if (t.endsWith("…") || t.contains("…。")) return;   // 被截断的半句话
        String key = t.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9]", "");
        if (key.length() > 14) key = key.substring(0, 14);
        if (key.isEmpty() || !seen.add(key)) return;
        out.add(t);
    }

    /** 从一段文字里挑 n 句最相关的，再按原文顺序排好，读起来才连贯。 */
    private static List<String> pick(String text, String q, int n) {
        List<String> ss = splitSentences(text);
        List<String> ok = new ArrayList<>();
        List<Integer> sc = new ArrayList<>();
        for (String s : ss) {
            int v = scoreSentence(s, q);
            if (v <= 0) continue;
            ok.add(s);
            sc.add(v);
        }
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < ok.size(); i++) idx.add(i);
        idx.sort((x, y) -> sc.get(y) - sc.get(x));
        List<Integer> keep = new ArrayList<>();
        for (int i = 0; i < Math.min(n, idx.size()); i++) keep.add(idx.get(i));
        java.util.Collections.sort(keep);
        List<String> out = new ArrayList<>();
        for (int i : keep) out.add(ok.get(i));
        return out;
    }

    /** 一句话值不值得进答案：含关键词、带数字（多为参数）、长度适中。 */
    private static int scoreSentence(String s, String q) {
        String t = s.trim();
        if (t.length() < 12) return -1;
        for (String b : BAD) if (t.contains(b)) return -1;
        int sc = 0;
        for (String term : terms(q)) if (t.length() >= 0 && t.contains(term)) sc += 5;
        if (t.matches(".*\\d.*")) sc += 2;
        if (t.length() >= 20 && t.length() <= 100) sc += 2;
        if (t.contains("？") || t.contains("?")) sc -= 3;
        if (t.contains("…") && t.length() < 30) sc -= 2;
        return sc;
    }

    /** 关键词：先剔掉疑问词/口头语，剩下的按整词 + 每 2 个字切一刀。 */
    private static String[] terms(String q) {
        String s = q.replaceAll("(为什么|是什么|什么是|是什么原因|怎么样|怎么|如何|多少|多久|哪些|哪个|哪种|"
                + "请问|帮我|查一下|查询|介绍一下|介绍|一下|能不能|可不可以|吗|呢|呀|啊|的|了)", " ");
        s = s.replaceAll("[\\s，。？！、,.?!:：；;]+", " ").trim();
        List<String> out = new ArrayList<>();
        for (String w : s.split(" ")) {
            if (w.length() >= 2) out.add(w);
            if (w.length() >= 4) {
                for (int i = 0; i + 2 <= w.length(); i += 2) out.add(w.substring(i, i + 2));
            }
        }
        if (out.isEmpty()) {
            // 全是单字（「天为什么是蓝色」剔完只剩「天蓝色」）就走单字组合
            String raw = q.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9]", "");
            for (int i = 0; i + 2 <= raw.length(); i++) out.add(raw.substring(i, i + 2));
            if (out.isEmpty() && raw.length() >= 2) out.add(raw);
        }
        return out.toArray(new String[0]);
    }

    /** 用户是在问一件事（而不是给关键词）。这类问题直接信引擎排名第一条。 */
    private static boolean questionLike(String q) {
        return q.matches(".*(为什么|怎么|如何|是什么|什么是|多少|多久|哪些|哪个|哪种|吗|呢|？|\\?).*");
    }

    /** 切句：按中文句末标点和换行切，过长的再按逗号切。 */
    private static List<String> splitSentences(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            cur.append(ch);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '；' || ch == ';' || ch == '\n') {
                flush(out, cur.toString());
                cur.setLength(0);
            }
        }
        flush(out, cur.toString());
        return out;
    }

    private static void flush(List<String> out, String raw) {
        String t = raw.replaceAll("\\s+", " ").trim();
        if (t.length() < 8) return;
        if (t.length() > 200) {
            for (String part : t.split("[，,]")) {
                String p = part.trim();
                if (p.length() >= 12) out.add(p);
            }
            return;
        }
        out.add(t);
    }

    /**
     * 排序：保留搜索引擎自己的排名（它比我这套关键词打分准），
     * 只把商城/导购站挪到最后 —— 它们的正文和摘要全是买东西的话术。
     */
    private static List<Hit> order(String q, List<Hit> hits) {
        List<Hit> good = new ArrayList<>(), shop = new ArrayList<>();
        for (Hit h : hits) {
            if (onList(h.url, SHOP_DOMAINS)) shop.add(h);
            else good.add(h);
        }
        good.addAll(shop);
        return good;
    }

    private static int rel(Hit h, String q) {
        int sc = 0;
        for (String t : terms(q)) {
            if (h.title.contains(t)) sc += 6;
            if (h.desc.contains(t)) sc += 2;
        }
        if (onList(h.url, SHOP_DOMAINS)) sc -= 18;
        if (h.title.contains("京东") || h.title.contains("淘宝") || h.title.contains("商城")
                || h.title.contains("旗舰店") || h.title.contains("多少钱")) sc -= 8;
        if (h.title.contains("官网") || h.title.contains("百科")) sc += 3;
        if (onList(h.url, new String[]{"baike.baidu.com", "wikipedia.org", "consumer.huawei.com"})) sc += 3;
        if (h.desc.length() < 20) sc -= 2;
        return sc;
    }

    private static boolean onList(String url, String[] domains) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        for (String d : domains) if (u.contains(d)) return true;
        return false;
    }

    /** 答案后面那句「据某某」，只报两个来源，念着不啰嗦。 */
    private static String sources(List<Hit> good) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(2, good.size()); i++) {
            String n = siteOf(good.get(i).url);
            if (n.isEmpty() || sb.indexOf(n) >= 0) continue;
            if (sb.length() > 0) sb.append("、");
            sb.append(n);
        }
        return sb.length() == 0 ? "网络资料" : sb.toString();
    }

    private static String siteOf(String url) {
        String h = host(url);
        if (h.isEmpty()) return "";
        String u = h.startsWith("www.") ? h.substring(4) : h;
        String[][] map = {
                {"consumer.huawei.com", "华为官网"}, {"huawei.com", "华为官网"},
                {"vmall.com", "华为商城"}, {"baike.baidu.com", "百度百科"},
                {"zhihu.com", "知乎"}, {"wikipedia.org", "维基百科"},
                {"jd.com", "京东"}, {"thepaper.cn", "澎湃新闻"}, {"people.com.cn", "人民网"},
                {"xinhuanet.com", "新华网"}, {"163.com", "网易"}, {"sina.com.cn", "新浪"},
                {"sohu.com", "搜狐"}, {"cnblogs.com", "博客园"}, {"csdn.net", "CSDN"},
                {"apple.com", "苹果官网"}, {"mi.com", "小米官网"}, {"samsung.com", "三星官网"}
        };
        for (String[] kv : map) if (u.endsWith(kv[0]) || u.contains(kv[0])) return kv[1];
        return u;
    }

    /** 打开一个页面，抽出正文段落。打不开（403、超时）就返回空。 */
    private static String pageText(String url) {
        if (url == null || !url.startsWith("http")) return "";
        String html = fetch(url, 6000, 9000);
        if (html == null || html.length() < 500) return "";
        String s = html
                .replaceAll("(?is)<!--.*?-->", " ")
                .replaceAll("(?is)<(script|style|noscript|svg|iframe|head|form)[^>]*>.*?</\\1>", " ");
        List<String> parts = new ArrayList<>();
        Matcher m = Pattern.compile("(?is)<p[^>]*>(.*?)</p>").matcher(s);
        while (m.find() && parts.size() < 60) {
            String t = clean(m.group(1));
            if (t.length() >= 18) parts.add(t);
        }
        if (parts.size() < 2) {
            // 没有段落标签的页面：整页文字按句子切，交给 pick 去挑
            parts.clear();
            String plain = clean(s);
            if (plain.length() < 80) return "";
            parts.add(plain);
        }
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 4000) break;
            sb.append(p).append('\n');
        }
        return sb.toString();
    }

    /** 去标签、解实体、合空白；属性残渣整句丢掉（页面结构烂的时候会出现）。 */
    private static String clean(String s) {
        if (s == null) return "";
        String t = s.replaceAll("(?is)<[^>]*>", " ");
        t = unescape(t).replaceAll("\\s+", " ").trim();
        if (t.contains("href=") || t.contains("javascript:") || t.contains("=\"http")) return "";
        return t;
    }

    private static String unescape(String s) {
        String t = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&mdash;", "—").replace("&ldquo;", "“").replace("&rdquo;", "”")
                .replace("&hellip;", "…").replace("&middot;", "·").replace("&times;", "×")
                .replace("&deg;", "度").replace("&plusmn;", "±").replace("&copy;", "©");
        Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]{1,6});").matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            try {
                int cp = Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16);
                m.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Throwable e) {
                m.appendReplacement(sb, "");
            }
        }
        m.appendTail(sb);
        // 剩下没认出来的命名实体（&NoBreak; 这种）直接搬走，别念给用户听
        return sb.toString().replaceAll("&[A-Za-z][A-Za-z0-9]{1,10};", " ");
    }

    /** 必应 RSS：<item> 里有标题、链接、摘要，最干净。 */
    private static List<Hit> parseRssHits(String xml) {
        List<Hit> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?is)<item>(.*?)</item>").matcher(xml);
        while (m.find() && out.size() < 10) {
            String it = m.group(1);
            Hit h = new Hit();
            h.title = clean(tagOf(it, "title"));
            h.url = tagOf(it, "link").replace(" ", "");
            h.desc = clean(tagOf(it, "description"));
            if (h.title.isEmpty() || h.url.isEmpty()) continue;
            out.add(h);
        }
        return out;
    }

    /** 网页版搜索结果：标题在 h3 里的 a 标签，链接直接从 href 取。 */
    private static List<Hit> parseWebHits(String html) {
        List<Hit> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?is)<h3[^>]*>(.*?)</h3>").matcher(html);
        while (m.find() && out.size() < 10) {
            Matcher a = Pattern.compile("(?is)<a[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>").matcher(m.group(1));
            if (!a.find()) continue;
            Hit h = new Hit();
            h.url = a.group(1).replace("&amp;", "&");
            h.title = clean(a.group(2));
            if (h.title.isEmpty()) continue;
            out.add(h);
        }
        return out;
    }

    private static String tagOf(String s, String name) {
        Matcher m = Pattern.compile("<" + name + "[^>]*>(.*?)</" + name + ">", Pattern.DOTALL).matcher(s);
        if (!m.find()) return "";
        String v = m.group(1);
        return v.replace("<![CDATA[", "").replace("]]>", "")
                .replaceAll("(?is)<[^>]*>", " ")
                .trim();
    }

    /** 搜索引擎的验证码/拦截页。 */
    private static boolean challenge(String html) {
        return html.contains("安全验证") || html.contains("请输入验证码") || html.contains("captcha")
                || html.contains("人机验证") || html.contains("访问异常");
    }

    private static String host(String url) {
        try {
            String h = new java.net.URI(url).getHost();
            return h == null ? "" : h;
        } catch (Throwable e) {
            return "";
        }
    }

    private static String fetch(String url) {
        return fetch(url, 9000, 12000);
    }

    /**
     * 抓一个网页。踩过的坑都在这儿：
     * ① 带 gzip 头就得自己解压，否则拿到乱码，一条结果都解析不出来；
     * ② 国内站点很多是 GBK，光信 Content-Type 会乱码，要再看页面里的 <meta charset>；
     * ③ 手机 UA 比桌面 UA 更容易拿到没被拦的结果页。
     */
    private static String fetch(String url, int connMs, int readMs) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(connMs);
            con.setReadTimeout(readMs);
            con.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/124.0.0.0 Mobile Safari/537.36");
            con.setRequestProperty("Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            con.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            con.setRequestProperty("Accept-Encoding", "gzip");
            con.setInstanceFollowRedirects(true);
            if (con.getResponseCode() >= 400) return null;
            java.io.InputStream in = con.getInputStream();
            String gz = con.getContentEncoding();
            if (gz != null && gz.toLowerCase(Locale.ROOT).contains("gzip")) {
                in = new java.util.zip.GZIPInputStream(in);
            }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0 && total < 3000000) {
                bo.write(buf, 0, n);
                total += n;
            }
            in.close();
            byte[] data = bo.toByteArray();
            return new String(data, charsetOf(con.getContentType(), data));
        } catch (Exception e) {
            return null;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    private static String charsetOf(String contentType, byte[] data) {
        String cs = "";
        if (contentType != null) {
            int i = contentType.toLowerCase(Locale.ROOT).indexOf("charset=");
            if (i > 0) {
                cs = contentType.substring(i + 8).trim();
                int semi = cs.indexOf(';');
                if (semi > 0) cs = cs.substring(0, semi);
            }
        }
        if (cs.isEmpty() || "utf-8".equalsIgnoreCase(cs)) {
            String head = new String(data, 0, Math.min(data.length, 2048),
                    java.nio.charset.StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            int i = head.indexOf("charset=");
            if (i >= 0) {
                StringBuilder b = new StringBuilder();
                for (int j = i + 8; j < head.length() && b.length() < 12; j++) {
                    char ch = head.charAt(j);
                    if (ch == '"' || ch == '\'' || ch == '/' || ch == '>' || ch == ' ' || ch == ';') break;
                    b.append(ch);
                }
                String sniff = b.toString().trim();
                if (!sniff.isEmpty()) cs = sniff;
            }
        }
        if (cs.isEmpty()) return "UTF-8";
        try {
            java.nio.charset.Charset.forName(cs);
            return cs;
        } catch (Throwable e) {
            return "UTF-8";
        }
    }

    // ============================ 杂项 ============================

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static String fmt(long t) {
        return new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(t));
    }
}
