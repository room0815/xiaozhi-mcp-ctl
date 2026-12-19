#!/bin/bash
# 小智 MCP 控制台 —— 打包脚本
# 现在用 Gradle + Android Gradle Plugin：因为要打包进本地 OCR 模型（ML Kit），
# 手工 aapt2 那套没法解析依赖。用法：bash build.sh（正式包） / bash build.sh debug（带模拟器 ABI）
set -e
cd "$(dirname "$0")"

# 需要的环境（按你的机器改）：JAVA_HOME 指向 JDK 17；GRADLE_BIN 指向 gradle 8.7+ 的可执行文件；
# Android SDK 位置由 local.properties 的 sdk.dir 或 ANDROID_HOME 提供。
export JAVA_HOME="${JAVA_HOME:?请先设置 JAVA_HOME 指向 JDK 17}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
GRADLE="${GRADLE_BIN:-gradle}"

VERSION="1.7.6"
if [ "$1" = "debug" ]; then
  "$GRADLE" assembleDebug -PallAbi --no-daemon
  cp "build/outputs/apk/debug/XiaoZhiMcpCtl-debug.apk" "build/XiaoZhiMcpCtl_${VERSION}_debug.apk"
  echo "调试包：build/XiaoZhiMcpCtl_${VERSION}_debug.apk"
else
  "$GRADLE" assembleRelease --no-daemon
  cp "build/outputs/apk/release/XiaoZhiMcpCtl-release.apk" "build/XiaoZhiMcpCtl_${VERSION}.apk"
  echo "正式包：build/XiaoZhiMcpCtl_${VERSION}.apk"
fi
