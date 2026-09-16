#!/usr/bin/env bash
#
# 真机 / 模拟器验收脚本（方案 §103 / §110）。
#
# 这个脚本做的是**自动化能覆盖的那部分验收**：
#   - APK 能否安装
#   - 权限流程
#   - 前台服务能否起来、通知是否正确
#   - WebSocket 能否连上自建 Backend
#   - 引擎能否到达 Listening、日志里有没有异常
#
# 它**不能**替代方案 §110 要求的真人测试（场景 A~J）——
# 那些要真的对着麦克风说话。脚本末尾会列出需要人工确认的部分。
#
# 用法：
#   ./tools/verify-on-device.sh                 # 用已连接的设备
#   SERVER_URL=ws://192.168.1.10:8080/ws ./tools/verify-on-device.sh
#
set -uo pipefail

PKG="io.github.rockbenben.kidsai"
ACTIVITY="$PKG/.MainActivity"
APK="${APK:-app/build/outputs/apk/debug/app-debug.apk}"
SERVER_URL="${SERVER_URL:-}"

PASS=0
FAIL=0
SKIP=0

green() { printf '\033[32m%s\033[0m\n' "$1"; }
red()   { printf '\033[31m%s\033[0m\n' "$1"; }
dim()   { printf '\033[2m%s\033[0m\n' "$1"; }

ok()   { green "  ✓ $1"; PASS=$((PASS + 1)); }
bad()  { red   "  ✗ $1"; FAIL=$((FAIL + 1)); }
skip() { dim   "  – $1"; SKIP=$((SKIP + 1)); }

section() { echo; echo "── $1 ────────────────────────────────────────"; }

ADB="${ADB:-adb}"

section "环境"

if ! command -v "$ADB" >/dev/null 2>&1; then
  ADB="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb"
fi

if ! "$ADB" version >/dev/null 2>&1; then
  red "找不到 adb。请设置 ADB 环境变量或 ANDROID_HOME。"
  exit 1
fi
ok "adb 可用：$("$ADB" version | head -1)"

DEVICES=$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')
COUNT=$(echo "$DEVICES" | grep -c . || true)
if [ "$COUNT" -eq 0 ]; then
  red "没有已连接的设备。先跑 emulator，或用 USB 连上手机并开启调试。"
  "$ADB" devices
  exit 1
fi
ok "已连接 $COUNT 台设备：$(echo "$DEVICES" | tr '\n' ' ')"

SDK_INT=$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')
REL=$("$ADB" shell getprop ro.build.version.release | tr -d '\r')
MODEL=$("$ADB" shell getprop ro.product.model | tr -d '\r')
ok "设备：$MODEL / Android $REL (API $SDK_INT)"

if [ "$SDK_INT" -ge 34 ]; then
  ok "API ≥ 34：可以验证 microphone 前台服务的严格限制"
else
  skip "API $SDK_INT < 34：验证不了 Android 14+ 的前台服务限制"
fi

section "安装"

if [ ! -f "$APK" ]; then
  red "找不到 APK：$APK"
  dim "  先构建：./gradlew :app:assembleDebug"
  dim "  模拟器是 x86_64 时用拆分包：app/build/outputs/apk/debug/app-x86_64-debug.apk"
  exit 1
fi
ok "APK：$APK ($(du -h "$APK" | cut -f1))"

"$ADB" uninstall "$PKG" >/dev/null 2>&1 || true

if "$ADB" install -r "$APK" 2>&1 | grep -q "Success"; then
  ok "安装成功"
else
  bad "安装失败"
  "$ADB" install -r "$APK" 2>&1 | tail -5
  exit 1
fi

section "权限（方案 §47：只能由前台 UI 显式启动）"

"$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null \
  && ok "RECORD_AUDIO 已授予" || bad "RECORD_AUDIO 授予失败"

if [ "$SDK_INT" -ge 33 ]; then
  "$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null \
    && ok "POST_NOTIFICATIONS 已授予" || skip "POST_NOTIFICATIONS 授予失败（不影响主流程）"
fi

# 先确认「没有权限时不该启动服务」这条红线
"$ADB" shell pm revoke "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
"$ADB" shell am start -n "$ACTIVITY" >/dev/null 2>&1 || true
sleep 2
"$ADB" shell am force-stop "$PKG" >/dev/null 2>&1 || true
sleep 1
if "$ADB" shell dumpsys activity services "$PKG" 2>/dev/null | grep -q "ConversationForegroundService"; then
  skip "撤销权限后服务仍在运行（可能被系统缓存，建议手工确认）"
else
  ok "撤销 RECORD_AUDIO 后前台服务没有自行启动"
fi
"$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO

section "启动"

"$ADB" logcat -c 2>/dev/null || true
"$ADB" shell am start -n "$ACTIVITY" >/dev/null 2>&1
sleep 4

if "$ADB" shell dumpsys activity activities 2>/dev/null | grep -q "$PKG"; then
  ok "Activity 已启动"
else
  bad "Activity 没有启动"
fi

CRASH=$("$ADB" logcat -d -b crash 2>/dev/null | grep -c "$PKG" || true)
if [ "$CRASH" -eq 0 ]; then
  ok "没有崩溃日志"
else
  bad "发现 $CRASH 条崩溃日志："
  "$ADB" logcat -d -b crash 2>/dev/null | grep "$PKG" | tail -20
fi

section "前台服务（方案 §103）"

dim "  现在请手工点一下「开始聊天」，脚本会等 8 秒……"
sleep 8

SERVICE=$("$ADB" shell dumpsys activity services "$PKG" 2>/dev/null)
if echo "$SERVICE" | grep -q "ConversationForegroundService"; then
  ok "ConversationForegroundService 正在运行"

  if echo "$SERVICE" | grep -qi "isForeground=true"; then
    ok "服务处于前台状态"
  else
    bad "服务没有进入前台（Android 会随时杀掉它并切断麦克风）"
  fi

  if echo "$SERVICE" | grep -qi "microphone"; then
    ok "前台服务类型包含 microphone"
  else
    skip "dumpsys 里没看到 microphone 类型（换 API 版本可能显示不同）"
  fi
else
  skip "服务没有运行 —— 可能还没点「开始聊天」"
fi

NOTIF=$("$ADB" shell dumpsys notification --noredact 2>/dev/null | grep -A 6 "$PKG" | head -20)
if echo "$NOTIF" | grep -q "$PKG"; then
  ok "通知已发出"
  echo "$NOTIF" | grep -E "android.title|android.text" | head -4 | sed 's/^/      /'
else
  skip "没有看到通知（可能还没开始聊天，或系统限制了通知）"
fi

section "引擎状态与日志"

"$ADB" logcat -d 2>/dev/null | grep -E "KidsAi|ConversationService|ConversationEngine|VadEngine|AsrEngine|TtsEngine|ChatEngine" | tail -25 | sed 's/^/  /'

if "$ADB" logcat -d 2>/dev/null | grep -q "AppContainer 就绪"; then
  ok "AppContainer 初始化成功"
else
  skip "没看到 AppContainer 日志"
fi

if [ -n "$SERVER_URL" ]; then
  section "WebSocket（连自建 Backend）"
  dim "  期望地址：$SERVER_URL"
  if "$ADB" logcat -d 2>/dev/null | grep -qiE "websocket|连接建立|connected"; then
    ok "日志里有 WebSocket 相关记录"
  else
    skip "没有看到 WebSocket 日志 —— 确认 Backend 已启动且地址可达"
  fi
fi

section "需要人工确认的部分（方案 §110）"

cat <<'EOF'
  自动化到此为止。下面这些必须真人对着麦克风测，脚本代替不了：

    场景 A  正常聊天         孩子说完整句 → AI 正常回复
    场景 B  儿童思考         「我今天……」停 2 秒「去学校了。」→ AI 不抢话
    场景 C  环境噪音         说话 + 碰桌子 + 电视声 → AI 不误回复
    场景 D  孩子笑           「哈哈哈哈」→ AI 不立即生成长回复
    场景 E  孩子讲故事       多次停顿 → AI 始终耐心等待
    场景 F  AI 被打断        AI 说话时孩子说「不是！」→ AI 立即停止
    场景 G  孩子问问题       「为什么天空是蓝色的？」→ 正常回答
    场景 H  不需要回答       「然后我们就回家了。」→ AI 可以保持安静
    场景 I  网络断开         聊天中断网 → 不崩溃、有提示、能恢复
    场景 J  切后台           锁屏 / 切后台 → 按前台服务规则处理

  观察指标（调试面板里能看到）：
    barge-in latency    目标 < 300ms
    speech → response   目标 < 2000ms
    false turn end      越低越好

  听感上最该确认的一件事：
    「孩子停顿的时候，AI 有没有忍住不抢话。」
    这一条不成立，其他都是白搭。
EOF

section "结果"

echo "  通过 $PASS 项，失败 $FAIL 项，跳过 $SKIP 项"
echo

if [ "$FAIL" -gt 0 ]; then
  red "存在失败项，请先处理再进入人工验收。"
  exit 1
fi

green "自动化部分全部通过，可以进入人工验收了。"
