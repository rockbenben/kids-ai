#!/usr/bin/env python3
"""从测试报告生成 README 里的测试清单。

## 为什么要有这个脚本

README 里那张表原本是**手写**的，于是它飘了：写着「合计 367 个用例」，
实际是 697；还有 25 个测试类**根本没被列进去**。

这不是笔误，是这类清单的必然命运：

```text
每加一个测试类 / 每加几条用例 → 都要记得回来改这张表
没人会记得                  → 表里的数字只反映「最后一次有人想起来」的时刻
```

而它比「没有这张表」更糟 —— 一张看起来权威的错表，会让人对**其他**文档也失去信任。

所以分工改成：

```text
用例数    ← 本脚本从 app/build/test-results/ 读出来，不可能飘
覆盖说明  ← 保留人工写的那一列（更有价值），新类从测试自己的 KDoc 里取第一句
合计      ← 本脚本算
```

新加的测试类会**自动出现在表里**（说明那列取它自己的 KDoc），
所以不可能再出现「漏了一个类」这种情况。

## 用法

```bash
# 先跑测试，让报告是新的
./gradlew :app:testDebugUnitTest
python3 tools/test-inventory.py

# CI 里检查是否过期（不改文件，只报错）
python3 tools/test-inventory.py --check
```
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
RESULTS_DIR = REPO / "app/build/test-results/testDebugUnitTest"
README = REPO / "README.md"

BEGIN_MARK = "<!-- BEGIN: test-inventory -->"
END_MARK = "<!-- END: test-inventory -->"

# 表格里的一行：| `ClassName` | 12 | 说明 |
ROW_RE = re.compile(r"^\|\s*`([A-Za-z0-9_]+)`\s*\|\s*(\d+)\s*\|\s*(.*?)\s*\|\s*$")


def collect_results() -> dict[str, tuple[str, int]]:
    """从 JUnit XML 报告里读出 {简单类名: (全限定名, 用例数)}。"""
    if not RESULTS_DIR.is_dir():
        sys.exit(
            f"找不到测试报告目录：{RESULTS_DIR}\n"
            "先跑一次 ./gradlew :app:testDebugUnitTest",
        )

    found: dict[str, tuple[str, int]] = {}
    for xml in sorted(RESULTS_DIR.glob("TEST-*.xml")):
        root = ET.parse(xml).getroot()
        fqn = root.get("name") or ""
        count = int(root.get("tests") or 0)
        if not fqn:
            continue
        simple = fqn.rsplit(".", 1)[-1]
        found[simple] = (fqn, count)

    if not found:
        sys.exit(f"{RESULTS_DIR} 里没有 TEST-*.xml —— 测试跑过吗？")

    guard_against_filtered_run(found)
    return found


def guard_against_filtered_run(found: dict[str, tuple[str, int]]) -> None:
    """挡住「拿一次**筛选过的**测试运行去重写 README 那张表」。

    ## 为什么需要它

    Gradle 每次跑 `testDebugUnitTest` 都会**清空并重写**报告目录 ——
    包括带 `--tests "io.github.rockbenben.kidsai.tts.*"` 那种筛选运行。
    于是「跑一个类调试 → 顺手重跑本脚本」会把 README 里那张
    「全仓库测试清单」改成**只剩那一个类**的样子，而且看起来完全正常。

    实测（2026-09-19 全量审计）：一次筛选运行之后重跑本脚本，
    表头从「94 个类，1180 个用例」变成了「42 个类，485 个用例」——
    一张看起来权威的错表，正是这个脚本存在的意义所要防的东西。

    ## 判据

    测试**源码**里的 `*Test.kt` 有多少个，报告里就该有多少个（允许少量出入：
    有的类可能被 `@Ignore`、有的文件里有两个类）。
    报告里的类数**远少于**源码里的类数 ⇒ 那是一次筛选运行 ⇒ 拒绝写。

    ## 为什么是「远少于」而不是「相等」

    相等的话，任何一个新增/删除测试类的中间状态都会让脚本拒绝工作 ——
    那会把人逼去绕过它。这里只拦「明显不是全量」的那一类。
    """
    source_classes = {p.stem for p in (REPO / "app/src/test").rglob("*Test.kt")}
    if not source_classes:
        return
    ratio = len(found) / len(source_classes)
    if ratio >= 0.8:
        return
    sys.exit(
        f"⚠️ 报告里只有 {len(found)} 个测试类，而源码里有 {len(source_classes)} 个"
        f"（{ratio:.0%}）——\n"
        f"   这看起来是**一次筛选过的运行**（`--tests \"xxx.*\"`），"
        f"而不是全量。\n"
        f"   Gradle 每次都会清空重写 {RESULTS_DIR}，\n"
        f"   所以照着这份报告重写 README，会把「全仓库测试清单」改成只剩那一个类。\n"
        f"\n"
        f"   先跑一次全量：./gradlew :app:testDebugUnitTest\n"
        f"   （只是想看某个类的数字的话，别跑本脚本 —— 直接看报告 XML。）"
    )


def read_existing_descriptions() -> dict[str, str]:
    """从 README 现有的表里把人工写的「覆盖说明」捞出来，按类名索引。"""
    descriptions: dict[str, str] = {}
    for line in README.read_text(encoding="utf-8").splitlines():
        match = ROW_RE.match(line)
        if match:
            name, _count, description = match.groups()
            # 脚本自己填的占位不算「人工写的」，下次还要重新取
            if description and description != PLACEHOLDER:
                descriptions[name] = description
    return descriptions


PLACEHOLDER = "—"

KDOC_START_RE = re.compile(r"^\s*/\*\*")

# 一句话短于这个长度就换下一段去找。
#
# 有些测试类的 KDoc 第一行是「选路。」「构造。」这种**标题式**的短句，
# 真正的说明在下一段。直接取第一句会得到一列毫无信息量的说明 ——
# 而这一列存在的意义就是让人不用点进文件就知道这个测试在守什么。
MIN_DESCRIPTION_CHARS = 8


def description_from_source(simple_name: str, fqn: str) -> str | None:
    """新类没有人工说明时，取它自己 KDoc 里的第一句**够长**的话。

    比让脚本编一句强：测试类顶部的注释本来就是这个项目写得最认真的地方，
    而且它**就在被测代码旁边**，改了代码的人一定会看到。
    """
    relative = fqn.rsplit(".", 1)[0].replace(".", "/")
    source = REPO / "app/src/test/java" / relative / f"{simple_name}.kt"
    if not source.is_file():
        return None

    lines = source.read_text(encoding="utf-8").splitlines()

    # 收集第一个 KDoc 块的全部段落
    paragraphs: list[str] = []
    current: list[str] = []
    inside = False
    for line in lines:
        if not inside:
            if KDOC_START_RE.match(line):
                inside = True
            continue
        stripped = line.strip()
        if stripped.startswith("*/"):
            break
        stripped = stripped.lstrip("*").strip()
        if stripped:
            current.append(stripped)
        elif current:
            paragraphs.append(" ".join(current))
            current = []
    if current:
        paragraphs.append(" ".join(current))

    for paragraph in paragraphs:
        for stop in ("。", "："):
            head, sep, _ = paragraph.partition(stop)
            if sep and len(head) + 1 >= MIN_DESCRIPTION_CHARS:
                return head + sep
        if len(paragraph) >= MIN_DESCRIPTION_CHARS:
            return paragraph

    return None


def render(found: dict[str, tuple[str, int]], descriptions: dict[str, str]) -> str:
    rows: list[str] = []
    total = 0

    for simple, (fqn, count) in sorted(found.items(), key=lambda kv: kv[1][0]):
        total += count
        description = (
            descriptions.get(simple)
            or description_from_source(simple, fqn)
            or PLACEHOLDER
        )
        rows.append(f"| `{simple}` | {count} | {description} |")

    table = [
        "| 测试 | 用例数 | 覆盖内容 |",
        "| --- | --- | --- |",
        *rows,
        "",
        f"合计 **{total} 个用例**（{len(found)} 个测试类）。",
        "",
        "> 这张表由 `tools/test-inventory.py` 从测试报告生成 —— **不要手改数字**。",
        "> 加了测试之后跑一次 `./gradlew :app:testDebugUnitTest && python3 tools/test-inventory.py`。",
        "> 「覆盖内容」那一列是人工维护的（新类会自动取它自己的 KDoc 第一句）。",
    ]
    return "\n".join(table)


def splice(readme_text: str, block: str) -> str:
    start = readme_text.find(BEGIN_MARK)
    end = readme_text.find(END_MARK)
    if start < 0 or end < 0:
        sys.exit(f"README 里找不到标记 {BEGIN_MARK} / {END_MARK}")

    return (
        readme_text[: start + len(BEGIN_MARK)]
        + "\n"
        + block
        + "\n"
        + readme_text[end:]
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--check",
        action="store_true",
        help="只检查是否过期，不改文件（CI 用）",
    )
    args = parser.parse_args()

    found = collect_results()
    descriptions = read_existing_descriptions()
    updated = splice(README.read_text(encoding="utf-8"), render(found, descriptions))

    current = README.read_text(encoding="utf-8")
    if updated == current:
        print(f"测试清单是最新的：{len(found)} 个类，{sum(c for _, c in found.values())} 个用例")
        return 0

    if args.check:
        print(
            "README 的测试清单已经过期。\n"
            "跑一次 `python3 tools/test-inventory.py` 并把它一起提交。",
            file=sys.stderr,
        )
        return 1

    README.write_text(updated, encoding="utf-8")
    print(f"已更新 README：{len(found)} 个类，{sum(c for _, c in found.values())} 个用例")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
