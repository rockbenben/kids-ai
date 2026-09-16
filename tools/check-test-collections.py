#!/usr/bin/env python3
"""测试里的「收集集合」必须是并发安全的。

## 规矩

```text
测试替身里「另一条协程会改、断言要遍历」的集合必须是 CopyOnWriteArrayList。
Collections.synchronizedList **不够** —— 遍历照样会抛 ConcurrentModificationException。
```

## 为什么值得立一道门禁

这类缺陷**不是逻辑错，是随机红**：它取决于协程调度，本地跑十次可能只红一次，
而 CI 上会红在别人头上 —— 于是「这个测试是 flaky 的」变成共识，
**整条流水线的信号就被稀释了**。

实测：`DefaultTtsEngineTest` 里五处 `mutableListOf` 用来收集播放事件，
在一次**与它无关**的改动之后突然报 `ConcurrentModificationException`。
一查发现全仓库还有 16 处同款 —— 这条规矩早就写在记忆里了，
但「写在记忆里」不等于「有人守着」。

## 判据

同一个文件里，既有
```kotlin
val X = mutableListOf<T>()          // 或 Collections.synchronizedList(...)
```
又有一条
```kotlin
someFlow.collect { X += it }        // 或 { X.add(it) }
```
那个 `X` 就是危险点：收集发生在**另一条协程**上，而断言（`any` / `first` /
`filterIsInstance` / `for`）会在它还在跑的时候遍历。

用法：
```bash
python3 tools/check-test-collections.py           # 只打印
python3 tools/check-test-collections.py --check   # CI：有问题就退出码 1
```
"""

import pathlib
import re
import sys

TEST_ROOT = pathlib.Path("app/src/test")

# 声明处：val X = mutableListOf<...>() / Collections.synchronizedList(...)
DECL = re.compile(
    r"val\s+(\w+)\s*(?::[^=\n]*)?=\s*"
    r"(?:mutableListOf|(?:java\.util\.)?Collections\.synchronizedList)"
)
# 收集处：collect { X += it } / collect { X.add(it) }
COLLECT = r"collect\s*\{{\s*{name}\s*(?:\+=|\.add)"

SUGGESTION = "CopyOnWriteArrayList"


def find_violations():
    """返回 [(相对路径, 变量名, 行号)]。"""
    found = []
    for path in sorted(TEST_ROOT.rglob("*.kt")):
        text = path.read_text(encoding="utf-8")
        for match in DECL.finditer(text):
            name = match.group(1)
            if not re.search(COLLECT.format(name=name), text):
                continue
            line = text[: match.start()].count("\n") + 1
            found.append((path.as_posix(), name, line))
    return found


def main():
    check = "--check" in sys.argv
    violations = find_violations()

    if not violations:
        print(f"测试里的收集集合都是并发安全的（{SUGGESTION}）。")
        return 0

    print("=" * 70)
    print(f"⚠️ {len(violations)} 处收集集合不是并发安全的")
    print("=" * 70)
    print(
        "它们由**另一条协程**写入，而断言会在写入还没停的时候遍历 ——\n"
        "症状是随机 `ConcurrentModificationException`（本地可能跑十次才红一次）。\n"
    )
    for path, name, line in violations:
        print(f"  {path}:{line}    {name}")
    print(
        f"\n修法：把声明处的 `mutableListOf<...>()` / `Collections.synchronizedList(...)`\n"
        f"      换成 `{SUGGESTION}<...>()`。\n"
        "      ⚠️ `Collections.synchronizedList` **不够** —— 遍历照样会抛。"
    )
    return 1 if check else 0


if __name__ == "__main__":
    sys.exit(main())
