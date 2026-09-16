#!/usr/bin/env bash
#
# 面向用户的链接体检。
#
# ## 为什么需要它
#
# 目录里的 `apiKeyUrl`（「去申请一个」）与 `docs`（「接口文档」）是**给用户点的**。
# 上游改文档站结构时**不会通知任何人** —— 实测（2026-09-18）：SiliconFlow 把
# 文档站从 `/cn/api-reference/<组>/<名>` 换成 `/cn/docs/api/<名>-post`，
# 对话那一支留了重定向，**音频那一支直接 404**。
#
# 也就是说用户走到「设置 → 语音识别 → 接口文档」时会撞进一个 404，
# 而**没有任何测试会红**（测试不联网）。这类失效只能靠定期探活发现。
#
# ## 判据（⚠️ 别把「核不了」当成「坏了」）
#
#   200 / 2xx                 → 好
#   3xx 跳到登录页            → 好（只是要登录，例如 Mistral）
#   403 / 429                 → **反爬，从这台机器核不了**，不是坏链接
#                               （OpenAI 的 platform 页就是这种）
#   404 / 410 / 连不上        → 坏
#
# ⚠️ 输出**绝不能写 `/dev/null`**：某些 shell 环境（Windows Git Bash / 沙箱）
# 写不了它，curl 会返回 `(23) client returned ERROR on write of N bytes`，
# 于是**每一条都会被判成坏链接**。这里写到 `.tmp-links/` 下的真实文件，用完即弃。
#
# 用法：
#   bash tools/check-doc-links.sh          # 只体检 apiKeyUrl / docs
#   bash tools/check-doc-links.sh --all    # 连 endpoint 一起探（那些是 API 端点，不是给人看的页）

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

CATALOGS=(
  "app/src/main/java/io/github/rockbenben/kidsai/ai/provider/LlmProviderCatalog.kt"
  "app/src/main/java/io/github/rockbenben/kidsai/ai/provider/AsrProviderCatalog.kt"
)

TMP=".tmp-links"
mkdir -p "$TMP"
trap 'rm -rf "$TMP"' EXIT

UA="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
TIMEOUT=20

if [ "${1:-}" = "--all" ]; then
  PATTERN='(apiKeyUrl|docs|endpoint) = "https://[^"]+"'
else
  PATTERN='(apiKeyUrl|docs) = "https://[^"]+"'
fi

grep -hoE "$PATTERN" "${CATALOGS[@]}" \
  | sed 's/.*= "//; s/"$//' \
  | sort -u > "$TMP/urls.txt"

total=$(wc -l < "$TMP/urls.txt")
echo "共 $total 条链接（$( [ "${1:-}" = "--all" ] && echo "含 endpoint" || echo "只含 apiKeyUrl / docs" )）"
echo ""

ok=0; unreachable=0; broken=0
broken_list=""

while read -r url; do
  [ -z "$url" ] && continue

  # ⚠️ 状态码与退出码要**分开拿**：把 `|| echo ERR` 拼在命令替换里会得到
  # "303ERR" 这种半截值（curl 打了状态码、但最终那跳超时了），
  # 于是 case 匹配不上任何一个分支，被判成「❓ 核不了」——
  # 结论虽然没大错，但显示出来的东西没法看。
  code=$(curl -sS -m "$TIMEOUT" -A "$UA" -o "$TMP/sink" -w "%{http_code}" -L "$url" 2>"$TMP/err")
  rc=$?
  [ -z "$code" ] && code="000"

  case "$code" in
    2*)
      if [ "$rc" -eq 0 ]; then
        printf "  ✅ %-4s %s\n" "$code" "$url"; ok=$((ok + 1))
      else
        # 2xx 拿到了，但收尾那一步出错（多半是某个子资源超时）
        printf "  ✅ %-4s %s   （curl rc=%s，页面本身是好的）\n" "$code" "$url" "$rc"
        ok=$((ok + 1))
      fi ;;
    3*)
      # -L 之后还停在 3xx，通常是不做跳转的登录页 —— 按 skill 的判据这是「好」
      printf "  ✅ %-4s %s   （跳到登录页，链接是好的）\n" "$code" "$url"; ok=$((ok + 1)) ;;
    403|429)
      printf "  🔒 %-4s %s   （反爬，核不了；不是坏链接）\n" "$code" "$url"; unreachable=$((unreachable + 1)) ;;
    404|410)
      printf "  ❌ %-4s %s\n" "$code" "$url"; broken=$((broken + 1)); broken_list="$broken_list\n     $url" ;;
    000)
      printf "  ❓ 连不上 %s   （curl rc=%s）\n" "$url" "$rc"; unreachable=$((unreachable + 1)) ;;
    *)
      printf "  ❓ %-4s %s   （curl rc=%s）\n" "$code" "$url" "$rc"; unreachable=$((unreachable + 1)) ;;
  esac
done < "$TMP/urls.txt"

echo ""
echo "可用 $ok · 核不了 $unreachable · 坏 $broken"

if [ "$broken" -gt 0 ]; then
  echo ""
  echo "❌ 有 $broken 条真的坏了，用户点进去会撞 404："
  printf "%b\n" "$broken_list"
  echo ""
  echo "   修法：到上游文档站找当前地址（通常整棵树换了前缀），"
  echo "   改对应的 apiKeyUrl / docs，并在旁边写一句「什么时候换的、旧地址什么状态」。"
  exit 1
fi

echo ""
echo "没有发现坏链接。"
echo "（⚠️ 403 / 超时的那几条是「从这台机器核不了」，不是「没问题」——"
echo "  换台网络环境或过一段时间再跑一次。）"
