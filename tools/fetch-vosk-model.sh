#!/usr/bin/env bash
#
# 获取端侧语音识别模型（Vosk 中文小模型）。
#
# 为什么写成一个脚本而不是把模型提交进仓库：
#   它是一个 44MB 的二进制。放进 git 会让每次 clone 都变慢，而且它随时可以
#   重新下载 —— 用脚本换取一个轻量的仓库是划算的。
#
# 缺了它构建**不会失败**：App 会自动改用云端识别或自建后端。
# 但本机识别（免费、离线、音频不出设备）就用不了了，所以构建时会提示。
#
# 用法：
#   ./tools/fetch-vosk-model.sh
#
# 国内网络慢的话可以设镜像：
#   VOSK_MODEL_URL=https://你的镜像/vosk-model-small-cn-0.22.zip ./tools/fetch-vosk-model.sh

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST_DIR="$ROOT/app/src/main/assets/vosk"
DEST="$DEST_DIR/vosk-model-small-cn-0.22.zip"

MODEL_NAME="vosk-model-small-cn-0.22"
URL="${VOSK_MODEL_URL:-https://alphacephei.com/vosk/models/${MODEL_NAME}.zip}"

mkdir -p "$DEST_DIR"

if [ -f "$DEST" ]; then
  echo "已存在：$DEST"
  echo "（想重新下载就先删掉它）"
  exit 0
fi

echo "正在下载 $MODEL_NAME …"
echo "  来源  $URL"
echo "  目标  $DEST"
echo "  约 44MB，请稍等"
echo

# -L 跟随重定向；--fail 让 HTTP 错误变成非零退出码 ——
# 不加的话，一个 404 页面会被当成模型存下来，然后在运行时才炸。
#
# 先下到 `.part` 再改名，是为了**失败时不留下半个文件**：半个 zip 会被当成
# 已存在（`-f "$DEST"`），于是下次不再重下，而它在运行时才炸。
#
# ⚠️ 但有些受限环境不允许创建 `.part`（实测：报
# `Failed to open ... .part: No such file or directory`，而目录其实是可写的）。
# 那种情况下退一步直接下到最终路径 —— 宁可失去「失败不留半个文件」这个性质，
# 也不要让「取不到模型」变成一个解不开的死结。
if curl -L --fail --progress-bar -o "$DEST.part" "$URL"; then
  TARGET="$DEST.part"
else
  rm -f "$DEST.part"
  echo
  echo "⚠️  无法创建 $DEST.part（受限环境？），改为直接下载到最终路径。" >&2
  echo "   注意：这次如果中途失败，会留下一个不完整的 zip，需要手动删掉再重试。" >&2
  echo
  if ! curl -L --fail --progress-bar -o "$DEST" "$URL"; then
    rm -f "$DEST"
    echo
    echo "✗ 下载失败。" >&2
    echo "  手动下载的话，把 zip 放到：$DEST" >&2
    exit 1
  fi
  TARGET="$DEST"
fi

# 校验一下确实是 zip：下载到一个错误页面时，这一步会拦下来。
# 不校验的话，问题要到「用户第一次说话」时才暴露，而且现象是
# 「本机识别没反应」—— 和「模型没装」长得一模一样。
if ! head -c 2 "$TARGET" | grep -q "PK"; then
  rm -f "$TARGET"
  echo "✗ 下载到的不是 zip 文件（可能是错误页面或代理拦截）" >&2
  echo "  手动下载的话，把 zip 放到：$DEST" >&2
  exit 1
fi

if [ "$TARGET" != "$DEST" ]; then
  mv "$TARGET" "$DEST"
fi

echo
echo "✓ 完成：$(du -h "$DEST" | cut -f1)"
echo
echo "下一步：重新构建 APK。模型会被打进 assets，首次启动时解压到应用私有目录。"
