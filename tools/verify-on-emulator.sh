#!/usr/bin/env bash
#
# 在模拟器上做一次真实的端到端验证（方案 §103 / §110 的自动化部分）。
#
# 为什么写成「一个脚本跑完全程」：
# 模拟器是个长驻进程，如果分多条命令分别启动、分别操作，
# 中途父 shell 一退出，模拟器就会被一起回收 ——
# 前面所有的等待都白费。放进同一个进程树里最稳。
#
# 用法：
#   ./tools/verify-on-emulator.sh            # 不带后端
#   START_BACKEND=1 ./tools/verify-on-emulator.sh   # 顺带起参考 Backend 并验证连接
#
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-C:/Users/Administrator/AppData/Local/Android/Sdk}"
ADB="$SDK/platform-tools/adb.exe"
EMU="$SDK/emulator/emulator.exe"
AVD="${AVD:-kidsai_test}"
# 图形后端。默认 swiftshader_indirect（软件渲染）。
# 某些环境（比如容器/沙箱）下 SwiftShader 会在应用启动瞬间崩掉，
# 这时换 GPU_MODE=off 通常能绕过 —— 代价是看不到画面，但进程能起来。
GPU_MODE="${GPU_MODE:-swiftshader_indirect}"
PKG="io.github.rockbenben.kidsai"
APK="${APK:-$ROOT/app/build/outputs/apk/debug/app-x86_64-debug.apk}"
START_BACKEND="${START_BACKEND:-0}"
NODE_BIN="${NODE_BIN:-C:/Users/Administrator/.workbuddy-ai/binaries/node/versions/22.22.2-2/node.exe}"

EMU_PID=""
BACKEND_PID=""

# adb.exe 是 Windows 程序，认不了 Git Bash 的 /d/... 路径。
# 不转的话报错是「failed to stat ...: No such file or directory」，
# 看起来像文件不存在，其实是路径格式不对。
to_win() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else echo "$1"; fi
}

cleanup() {
  echo
  echo "── 清理 ──"
  [ -n "$BACKEND_PID" ] && kill "$BACKEND_PID" 2>/dev/null
  # node 有时不会立刻退出，等一下再确认端口释放
  sleep 1
  [ -n "$EMU_PID" ] && "$ADB" emu kill >/dev/null 2>&1
  [ -n "$EMU_PID" ] && kill "$EMU_PID" 2>/dev/null
  echo "  已清理"
}
trap cleanup EXIT

step() { echo; echo "── $1 ────────────────────────────────────────"; }

step "1/8 启动参考 Backend"
if [ "$START_BACKEND" = "1" ]; then
  ( cd "$ROOT/backend" && exec "$NODE_BIN" src/index.js > "$ROOT/backend/emulator-run.log" 2>&1 ) &
  BACKEND_PID=$!
  sleep 3
  if grep -q "监听" "$ROOT/backend/emulator-run.log" 2>/dev/null; then
    echo "  ✓ 后端已启动"
    sed 's/^/      /' "$ROOT/backend/emulator-run.log" | head -6
  else
    echo "  ✗ 后端没起来"
    cat "$ROOT/backend/emulator-run.log" 2>/dev/null | sed 's/^/      /'
  fi
else
  echo "  – 跳过（START_BACKEND=0）"
fi

step "2/8 启动模拟器"
"$EMU" -avd "$AVD" -no-window -no-snapshot -no-boot-anim \
  -gpu "$GPU_MODE" -camera-back none -camera-front none \
  -memory 2048 \
  -netdelay none -netspeed full > /tmp/emulator-run.log 2>&1 &
EMU_PID=$!
echo "  emulator pid=$EMU_PID"

step "3/8 等待开机"
"$ADB" wait-for-device 2>/dev/null
for i in $(seq 1 60); do
  BOOT="$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
  [ "$BOOT" = "1" ] && break
  sleep 3
done
if [ "$BOOT" != "1" ]; then
  echo "  ✗ 开机超时"
  tail -20 /tmp/emulator-run.log | sed 's/^/      /'
  exit 1
fi
echo "  ✓ 开机完成：Android $("$ADB" shell getprop ro.build.version.release | tr -d '\r') (API $("$ADB" shell getprop ro.build.version.sdk | tr -d '\r'))"

# boot_completed=1 之后包管理器可能还要几秒才可用。
# 不等它，install 会随机失败 —— 而且失败信息很难指向真正的原因。
for i in $(seq 1 20); do
  "$ADB" shell pm path android >/dev/null 2>&1 && break
  sleep 2
done
echo "  ✓ 包管理器就绪"

step "4/8 安装 APK"
"$ADB" uninstall "$PKG" >/dev/null 2>&1
INSTALL_OUT="$("$ADB" install -r "$(to_win "$APK")" 2>&1)"
if echo "$INSTALL_OUT" | grep -q "Success"; then
  echo "  ✓ 安装成功（$(du -h "$APK" | cut -f1)）"
else
  echo "  ✗ 安装失败："
  echo "$INSTALL_OUT" | sed 's/^/      /'
  exit 1
fi

step "5/8 授予权限"
"$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO && echo "  ✓ RECORD_AUDIO"
"$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS && echo "  ✓ POST_NOTIFICATIONS"

step "6/8 启动应用"
"$ADB" logcat -c 2>/dev/null
"$ADB" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 6
if "$ADB" shell "ps -A | grep -q $PKG" 2>/dev/null; then
  echo "  ✓ 进程存活"
else
  echo "  ✗ 进程不在"
fi

step "7/9 界面文案（降级横幅）"
# 这一项守的是排查体验：用户遇到「我说话它不理我」时，
# 界面上到底有没有一句话告诉他为什么。
#
# 最容易出问题的是「没配后端地址」这种情况 —— 它曾经退化成 DISCONNECTED，
# 而 DISCONNECTED 在界面上等于「正常的空闲」，于是表现成
# 「App 一切正常，但说什么都没反应」。所以这里直接去界面上找那句话。
UI_XML="/sdcard/kidsai-ui.xml"
"$ADB" shell uiautomator dump "$UI_XML" >/dev/null 2>&1 || true
UI_TEXT="$("$ADB" shell cat "$UI_XML" 2>/dev/null | tr '>' '\n' | grep -o 'text="[^"]*"' | sed 's/text="//;s/"$//' | grep -v '^$' || true)"

if [ -z "$UI_TEXT" ]; then
  echo "  – 取不到界面文本（uiautomator 不可用），跳过"
else
  echo "  界面上的文本："
  echo "$UI_TEXT" | head -20 | sed 's/^/      /'
  echo
  if echo "$UI_TEXT" | grep -q "服务器地址"; then
    echo "  ✓ 未配置后端时界面给出了「去设置里填地址」的提示"
  else
    echo "  – 界面上没有未配置提示（APK 里可能已经注入了 -Pkidsai.serverUrl）"
  fi
fi

step "8/9 应用日志"
"$ADB" logcat -d 2>/dev/null \
  | grep -iE "KidsAi|ConversationService|ConversationEngine|VadEngine|AsrEngine|TtsEngine|ChatEngine|AndroidRuntime|FATAL" \
  | tail -40 | sed 's/^/  /'

step "9/9 结果"

CRASH=$("$ADB" logcat -d -b crash 2>/dev/null | grep -c "$PKG" || true)
echo "  崩溃日志：$CRASH 条"

if [ "$START_BACKEND" = "1" ]; then
  echo "  后端收到的连接："
  grep -E "连接建立|连接关闭" "$ROOT/backend/emulator-run.log" 2>/dev/null | sed 's/^/      /' || echo "      （没有连接）"
fi

echo
echo "── 说明 ──"
cat <<'EOF'
  这个脚本能覆盖的：安装、权限、启动、进程存活、崩溃检查、
  界面上「未配置后端」的降级横幅、以及（带 START_BACKEND=1 时）
  客户端与自建 Backend 的真实 WebSocket 连接。

  它覆盖不了的：方案 §110 的场景 A~J —— 那些要真人对着麦克风说话。
  模拟器没有真实麦克风输入，所以 VAD 不会触发，整条语音链路走不起来。
  听感部分必须在真机上做。

  ⚠️ 受限环境（容器 / 沙箱）里模拟器进程有两种失败形态，日志里都不会有明确错误：
  - 卡在「等待开机」然后 adb 报 no devices（进程被外部回收）
  - 卡在「启动应用」然后报「进程不在」—— 模拟器在应用渲染**第一帧**时
    Segmentation fault。`-gpu` 的 swiftshader_indirect / off / guest
    三种模式都试过，都会崩，是沙箱图形栈的限制，不是 App 的问题。

  遇到这两种情况就在普通桌面环境下跑这个脚本。
  **界面本身可以改用 JVM 层的 Compose 界面测试来验证**（Robolectric，
  不需要 GPU、CI 上也能跑），见 app/src/test/java/.../ui/screen/。
EOF
