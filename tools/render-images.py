#!/usr/bin/env python3
"""把 `docs/images/*.svg` 渲染成同名 PNG。

## 为什么要渲染成 PNG

SVG 是**可编辑的源文件**，PNG 是**用来发布的**：

```text
SVG   文字是可选中的、改起来方便（直接改文本），但博客平台 / CDN 对它的支持不一致
PNG   到处都能显示，所以发布用这个
```

所以约定是：**改图改 SVG，然后跑本脚本重新渲染 PNG。**
（两个都提交进仓库 —— 只提交 PNG 的话，下次想改图就得重新画。）

## 为什么用浏览器渲染

这台机器上没有 ImageMagick / inkscape / rsvg-convert，
而 `convert` 是 **Windows 自带的那个**（做文件系统转换的），不是 ImageMagick —— 这是个经典陷阱。

好在 Chrome / Edge 都在，而它们本来就是最好的 SVG 渲染器。
所以做法是：把 SVG 包进一个尺寸精确的 HTML，用无头浏览器截图。

⚠️ `--force-device-scale-factor=2`：出 2 倍图，在视网膜屏上不糊。
⚠️ 渲染完会清掉临时目录（`docs/images/_render/`），不留在仓库里。

## 一个坑：SVG 里的文字**不走 Markdown**

第一版我在 SVG 的 `<text>` 里写了 `**加粗**`，渲染出来就是字面的两个星号。
SVG 里的文字要加粗只能用 `font-weight="700"`。
本脚本会**先扫一遍有没有残留的 `**`** 并报错 —— 这个错误人眼很容易漏掉
（图能出来，只是多两个星号，不盯着看发现不了）。

用法：
```bash
python3 tools/render-images.py            # 渲染全部
python3 tools/render-images.py 02         # 只渲染文件名含 "02" 的
python3 tools/render-images.py --check    # 只检查 SVG 干不干净（CI 用）
```
"""

import pathlib
import re
import shutil
import subprocess
import sys

IMAGES = pathlib.Path("docs/images")
WORK = IMAGES / "_render"

CHROME_CANDIDATES = [
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
]

VIEWBOX = re.compile(r'viewBox="0 0 (\d+) (\d+)"')


def find_browser() -> str:
    for path in CHROME_CANDIDATES:
        if pathlib.Path(path).exists():
            return path
    sys.exit(
        "找不到 Chrome / Edge —— 本脚本靠它们把 SVG 渲染成 PNG。\n"
        "（这台机器上没有 ImageMagick / inkscape / rsvg-convert；\n"
        " 注意 `convert` 是 Windows 自带的那个，**不是** ImageMagick。）",
    )


def check_svg_hygiene(svgs) -> list[str]:
    """SVG 里的文字不走 Markdown —— 残留的 `**` 会原样显示成星号。"""
    dirty = []
    for svg in svgs:
        text = svg.read_text(encoding="utf-8")
        if "**" in text:
            dirty.append(f"{svg.as_posix()}（{text.count('**') // 2} 处）")
    return dirty


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    check_only = "--check" in sys.argv

    if not IMAGES.is_dir():
        sys.exit(f"找不到 {IMAGES}")

    svgs = sorted(IMAGES.glob("*.svg"))
    if args:
        svgs = [s for s in svgs if any(a in s.name for a in args)]
    if not svgs:
        sys.exit("没有匹配的 SVG")

    dirty = check_svg_hygiene(svgs)
    if dirty:
        print("⚠️ SVG 里有 Markdown 的 `**` 标记 —— 它在 SVG 里不走 Markdown，会原样显示成星号：")
        for d in dirty:
            print(f"    {d}")
        print("\n  改法：去掉 `**`，要强调就用 <tspan font-weight=\"700\"> 或 font-weight=\"700\"。")
        return 1
    if check_only:
        print(f"{len(svgs)} 个 SVG 都干净（没有残留的 Markdown 标记）。")
        return 0

    browser = find_browser()
    WORK.mkdir(parents=True, exist_ok=True)

    ok = 0
    try:
        for svg in svgs:
            text = svg.read_text(encoding="utf-8")
            m = VIEWBOX.search(text)
            if not m:
                print(f"  ✗ {svg.name}：没有 viewBox，不知道渲染多大")
                continue
            w, h = int(m.group(1)), int(m.group(2))

            html = WORK / (svg.stem + ".html")
            html.write_text(
                "<!doctype html><meta charset='utf-8'>"
                "<style>html,body{margin:0;padding:0;background:#fff}"
                f"svg{{display:block;width:{w}px;height:{h}px}}</style>" + text,
                encoding="utf-8",
            )

            out = IMAGES / (svg.stem + ".png")
            subprocess.run(
                [
                    browser, "--headless=new", "--disable-gpu", "--hide-scrollbars",
                    "--force-device-scale-factor=2",
                    f"--window-size={w},{h}",
                    f"--screenshot={out.resolve()}",
                    html.resolve().as_uri(),
                ],
                capture_output=True,
                encoding="utf-8",
                errors="replace",
            )
            if out.exists() and out.stat().st_size > 2000:
                print(f"  ✓ {out.name}  {out.stat().st_size // 1024} KB  ({w}×{h} @2x)")
                ok += 1
            else:
                print(f"  ✗ {svg.name}：渲染出来的文件太小或不存在")
    finally:
        shutil.rmtree(WORK, ignore_errors=True)

    print(f"\n{ok}/{len(svgs)} 张渲染成功。")
    return 0 if ok == len(svgs) else 1


if __name__ == "__main__":
    sys.exit(main())
