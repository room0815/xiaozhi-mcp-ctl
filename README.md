# 小智 MCP 控制台（XiaoZhiMcpCtl）

把手机能力包成 **十二个中文 MCP 接口** 的安卓应用：连上小智的 MCP 接入点后，手机反过来当 MCP 服务端，小智说一句话就能调用手机上的本事。

## 官网

- **应用专属官网（GitHub Pages）**：<https://room0815.github.io/xiaozhi-mcp-ctl/>
- **项目下载页（官方服务）**：<https://a7be6a3cf47fd823b.app.workbuddy.host/?sharecode=NVYWEZQ6BN>
- **源码仓库（GitHub）**：<https://github.com/room0815/xiaozhi-mcp-ctl>
- **开发者个人官网**：<https://room0815.github.io>

> 下载页链接中的 `sharecode` 是访问凭据，请完整保留，不要删除 `?sharecode=` 部分。

当前版本 **1.7.6**（versionCode 27）。安装包下载与应用内 OTA 更新均走上面的官方服务。

## 它做什么

应用主动连接小智的 MCP 接入点（`wss://api.xiaozhi.me/mcp/?token=…`），扮演 MCP 服务端应答 `tools/list` / `tools/call`。每个能力都是一项中文接口，只有打开的开关，小智才看得到、调得动：

| 接口 | 说明 |
|---|---|
| 发送短信 | 直接发一条短信 |
| 查看最近短信 | 读最近几条短信内容 |
| 拨打电话 | 拨出电话，支持双卡选卡 |
| 查看通话记录 | 读最近通话 |
| 查找联系人 | 按名字查通讯录 |
| 播放音乐 | 播放本机音乐 |
| 微信发消息 | 自动化搜索联系人并写入正文发送（见下方已知问题） |
| 快捷指令 | 触发系统快捷方式 |
| 查询设备状态 | 电量、网络等 |
| 屏幕识别 | 离线 OCR（ML Kit 中文模型，打包在 APK 内）或读无障碍节点 |
| 联网搜索 | 多引擎兜底的网页搜索 |
| 直播弹幕 | 读抖音直播间弹幕 |

接入点只存在本机（`Store.java`），不进任何云端；页面上只显示尾号。接入点泄露请立即到小智官方后台解绑该智能体。

## 已知问题（持续优化中）

**微信发消息目前不太好用。** 这条链路依赖无障碍服务 + 内置输入法直写：部分机型的系统粘贴菜单失效、微信版本更新可能让控件树变化，发送成功率不稳定。后续版本会继续打磨；遇到发送异常，可在下载页回退旧版。

## 构建

需要 JDK 17、Android SDK（compileSdk 34）、Gradle 8.7+（AGP 8.4.0）。

```bash
# 设置 JAVA_HOME 指向 JDK 17 后
bash build.sh        # 正式包 → build/XiaoZhiMcpCtl_1.7.6.apk
bash build.sh debug  # 调试包（附带 x86_64，可装模拟器）
```

签名密钥不随源码分发：把你的 keystore 放到 `key/release.jks`（口令用环境变量 `KS_STORE_PASS` / `KS_KEY_PASS`，别名 `KS_ALIAS`，默认 `xiaozhi`）；没有 keystore 时自动回退 debug 签名。

## 目录

```
AndroidManifest.xml   清单与权限声明
src/                  全部 Java 源码（无障碍、WebSocket、MCP、OCR、微信、抖音弹幕等）
res/                  界面资源
assets/               离线页面（用户协议、签名页等）
build.gradle          AGP 配置（签名改为可选，见上）
build.sh              打包脚本
```

## 许可

本项目基于 **MIT 协议**开源，并附加**非商业用途限制条款**：仅供学习、研究和个人非商业用途使用，**禁止任何商业用途及一切形式的牟利**（出售、收费分发、广告变现、集成进商业产品等）。完整条款见 [LICENSE](LICENSE)；克隆或下载本仓库即表示你已阅读并接受该许可。
