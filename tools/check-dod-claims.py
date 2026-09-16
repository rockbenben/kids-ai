#!/usr/bin/env python3
"""核对 `docs/DEFINITION-OF-DONE.md` 里手写的用例数，并（可选）自动修正。

## 为什么需要它

DoD 是「声称 + 证据」的清单，而证据大多是**测试类名 + 用例数**：

    直连 LLM（OpenAI 兼容）  ✅  `DirectOpenAiLlmProviderTest` 25 个

这类数字**没有任何东西守着**：
```text
测试加了用例        → 没人会回来改这个数字
测试类改了名        → 同上
CI                  → 只跑代码，不读文档
```

实测（2026-09-18）：27 处「`XxxTest` N 个」里 **7 处是错的**，
而**头条那一行**（「总计 493 个 Android 单元测试 + 105 个后端测试」）
实际是 **812 + 111** —— 也就是说这份「完成度声明」自己先飘了。

一张看起来权威但是错的表，比没有这张表更糟 —— 它会让人对**其他**文档也失去信任。

## 子集声称怎么处理

有些数字**故意**不是该类的总数，例如：

    `DegradationVisibilityTest` 3 个 + `ApiClientHealthTest` 7 个
    （指「后端自述的问题会传到界面上」这 3 条，而那个类一共 13 条）

所以约定：**子集声称要写成「`XxxTest` 里 N 个」**（带「里」）。
不带「里」的一律按**总数**核对。这样脚本不会把准确的子集误报成漂移 ——
第一版没这个约定，一口气报了 12 处，其中 5 处是假阳性。

## 用法

```bash
python3 tools/check-dod-claims.py          # 只报告，不改文件
python3 tools/check-dod-claims.py --fix    # 把对不上的数字改对
```

CI 里跑的是不带 `--fix` 的那个（`--check` 等价于默认行为，为可读性保留）。
"""

from __future__ import annotations

import argparse
import glob
import io
import os
import re
import sys

DOC = "docs/DEFINITION-OF-DONE.md"
KOTLIN_TESTS = "app/src/test"
BACKEND_TESTS = "backend/test"

# 「`XxxTest` 19 个」/「`XxxTest` 里 3 个」（后者是子集，不核对）
#
# ⚠️ `\s*` 必须在 `(里)?` **两边都有**：文档里写的是「`XxxTest` 里 3 个」，
# 反引号与「里」之间有一个空格。第一版只写了 `(里)?\s*`，
# 于是那条**匹配不上** —— 子集声称被当成总数核对，报出 5 处假阳性。
CLAIM_KOTLIN = re.compile(r"`([A-Z][A-Za-z0-9]*Test)`\s*(里)?\s*(\d+)\s*个")
# 「`backend/test/health.test.js` 5 个」
CLAIM_BACKEND = re.compile(r"`([A-Za-z0-9._/-]+\.test\.js)`\s*(里)?\s*(\d+)\s*个")
# 头条总数（用标记包起来，由本脚本生成）
TOTALS_BLOCK = re.compile(
    r"<!-- BEGIN: dod-totals -->(.*?)<!-- END: dod-totals -->", re.DOTALL
)


def kotlin_test_counts() -> dict[str, int]:
    """每个测试类的 @Test 条数。"""
    out: dict[str, int] = {}
    for path in glob.glob(os.path.join(KOTLIN_TESTS, "**", "*.kt"), recursive=True):
        src = io.open(path, encoding="utf-8").read()
        n = len(re.findall(r"^\s*@Test\b", src, re.M))
        if n:
            out[os.path.basename(path)[:-3]] = n
    return out


def backend_test_counts() -> dict[str, int]:
    """每个后端测试文件的用例数（node:test 的 test() / it()）。"""
    out: dict[str, int] = {}
    for path in glob.glob(os.path.join(BACKEND_TESTS, "*.test.js")):
        src = io.open(path, encoding="utf-8").read()
        out[os.path.basename(path)] = len(
            re.findall(r"^\s*(?:await\s+)?(?:test|it)\(", src, re.M)
        )
    return out


def compose_ui_test_count() -> int:
    """Compose 界面测试（Robolectric，跑在 JVM 上）的条数。

    判据是「这个文件用了 `createComposeRule`」—— 那正是把界面真渲染出来的标志。
    """
    total = 0
    for path in glob.glob(os.path.join(KOTLIN_TESTS, "**", "*.kt"), recursive=True):
        src = io.open(path, encoding="utf-8").read()
        if "createComposeRule" in src:
            total += len(re.findall(r"^\s*@Test\b", src, re.M))
    return total


def totals_block_text(kotlin_total: int, backend_total: int, compose_total: int) -> str:
    return (
        "<!-- BEGIN: dod-totals -->\n"
        f"总计 **{kotlin_total} 个 Android 单元测试 + {backend_total} 个后端测试**，全部通过。\n"
        f"其中 {compose_total} 个是 **Compose 界面测试**"
        "（Robolectric，跑在 JVM 上，CI 可跑）。\n"
        "<!-- END: dod-totals -->"
    )


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fix", action="store_true", help="把对不上的数字直接改对")
    # ⚠️ 这个参数**必须存在**，哪怕它什么都不做。
    #
    # docstring 里写着「CI 里跑的是不带 `--fix` 的那个（`--check` 等价于默认行为，
    # 为可读性保留）」—— 而 argparse 里原来**没有定义它**：
    # 谁照着那句话敲 `--check` 都会得到 `unrecognized arguments`。
    # 别的脚本都有 `--check`（scan-unwired / check-test-collections /
    # check-doc-references），所以这个不一致特别容易被踩到。
    ap.add_argument(
        "--check",
        action="store_true",
        help="等价于默认行为（只为和其他脚本保持一致的可读性）",
    )
    args = ap.parse_args()

    if not os.path.exists(DOC):
        print(f"找不到 {DOC} —— 请在仓库根目录运行", file=sys.stderr)
        return 2

    kotlin = kotlin_test_counts()
    backend = backend_test_counts()
    if not kotlin:
        print(f"没在 {KOTLIN_TESTS} 下找到测试 —— 请在仓库根目录运行", file=sys.stderr)
        return 2

    doc = io.open(DOC, encoding="utf-8").read()
    original = doc

    # ------------------------------------------------------------------
    # ① 逐条核对「`XxxTest` N 个」
    # ------------------------------------------------------------------
    checked = 0
    skipped_subsets = 0
    wrong: list[str] = []

    def fix_kotlin(m: re.Match) -> str:
        nonlocal checked, skipped_subsets
        name, subset, n = m.group(1), m.group(2), int(m.group(3))
        if subset:  # 「里 N 个」= 子集声称，不核对
            skipped_subsets += 1
            return m.group(0)
        real = kotlin.get(name)
        if real is None:
            wrong.append(f"{name:34s} 文档写 {n:>3}  但仓库里没有这个测试类")
            return m.group(0)
        checked += 1
        if real != n:
            wrong.append(f"{name:34s} 文档写 {n:>3}  实际 {real:>3}")
            return m.group(0).replace(f"{n} 个", f"{real} 个")
        return m.group(0)

    doc = CLAIM_KOTLIN.sub(fix_kotlin, doc)

    def fix_backend(m: re.Match) -> str:
        nonlocal checked, skipped_subsets
        path, subset, n = m.group(1), m.group(2), int(m.group(3))
        if subset:
            skipped_subsets += 1
            return m.group(0)
        real = backend.get(os.path.basename(path))
        if real is None:
            wrong.append(f"{path:34s} 文档写 {n:>3}  但仓库里没有这个文件")
            return m.group(0)
        checked += 1
        if real != n:
            wrong.append(f"{path:34s} 文档写 {n:>3}  实际 {real:>3}")
            return m.group(0).replace(f"{n} 个", f"{real} 个")
        return m.group(0)

    doc = CLAIM_BACKEND.sub(fix_backend, doc)

    # ------------------------------------------------------------------
    # ② 头条总数（由标记包起来的那一段，直接重新生成）
    # ------------------------------------------------------------------
    kotlin_total = sum(kotlin.values())
    backend_total = sum(backend.values())
    compose_total = compose_ui_test_count()
    new_totals = totals_block_text(kotlin_total, backend_total, compose_total)

    if TOTALS_BLOCK.search(doc):
        doc = TOTALS_BLOCK.sub(new_totals, doc, count=1)
    else:
        print("⚠️ 文档里没有 <!-- BEGIN: dod-totals --> 标记块 —— 头条数字没被管起来")

    # ------------------------------------------------------------------
    # ③ 报告 / 落盘
    # ------------------------------------------------------------------
    print(f"核对「`XxxTest` N 个」{checked} 处（跳过子集声称 {skipped_subsets} 处）")
    print(f"头条：Android {kotlin_total} · 后端 {backend_total} · 其中 Compose 界面 {compose_total}")

    if wrong:
        print(f"\n❌ {len(wrong)} 处对不上：")
        for w in wrong:
            print(f"   {w}")
    else:
        print("\n✅ 所有总数声称都一致")

    if args.fix:
        if doc != original:
            io.open(DOC, "w", encoding="utf-8").write(doc)
            print(f"\n已写回 {DOC}")
        else:
            print("\n（没有需要改的）")
        return 0

    if wrong or doc != original:
        print(
            "\n跑一次 `python3 tools/check-dod-claims.py --fix` 并把它一起提交。"
            "\n（子集声称请写成「`XxxTest` 里 N 个」，否则会被当成总数核对。）"
        )
        return 1

    print("\n✅ 文档与代码一致")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
