#!/usr/bin/env python3
"""找出「声明了但没接线」的候选成员。

## 判据（来自 unwired-declaration-audit）

> 如果这个值改了，哪一行代码的行为会变？

答不上来 = 没接线。

## 为什么是「候选」而不是「结论」

扫描只看**标识符在别的文件里有没有出现过**，它分不清：

```text
真死代码        —— 删
被否决的方案    —— 留，但注释要写清为什么留 + 有测试钉住
给外部用的扩展点 —— 留
```

所以它给的是**待查清单**。每一个都必须再回去读文档确认，
并对它做一次显式全仓库 grep，看到「只有声明那一行」才能删。

## 三个坑（都实测踩过，见 skill）

1. 只在单个文件里计数 → 定义在 A、被 B import 后调用的会被判死
2. 正则用负向后顾排除前导 `.` → 跨模块调用 `a.b.foo()` 全被排除
3. 只扫 main 不看 test → 分不出「完全没人用」和「只有测试在用」

用法：

```bash
python3 tools/scan-unwired.py            # 全部候选
python3 tools/scan-unwired.py --only-dead # 只看 main 和 test 里都没人用的
```
"""

from __future__ import annotations

import argparse
import collections
import os
import re
import sys

MAIN = "app/src/main/java"
TEST = "app/src/test/java"

# ---------------------------------------------------------------------------
# 「有消费者、有测试，但**没有生产者**」
#
# 这是 `DECL` 那套判据看不见的一类，因为事件子类型**天生会被提到**：
# reducer 里有一个 `is X -> …` 分支，测试里有两条用例。于是它在报告里
# 看起来活得好好的，而实际上**没有任何一行代码会发它** ——
# 状态机的那条分支永远不会被执行。
#
# 实测（2026-09-18）：`ConversationEvent.NoiseDetected` 就是这样。
#
# 判据刻意很窄：只查 `ConversationEvent` 的子类型，而且只认
# `dispatch(ConversationEvent.X` 这一种写法。理由是**精确** ——
# 事件只有这一条产生路径，所以「一个都没匹配到」必然意味着没有生产者。
# 放宽成「提到过类型名」的话，reducer 里的类型判断就会把它救活，回到原点。
# ---------------------------------------------------------------------------
EVENT_FILE = "app/src/main/java/io/github/rockbenben/kidsai/conversation/ConversationEvent.kt"

EVENT_DECL = re.compile(
    r"^[ \t]*data\s+(?:object|class)\s+(\w+)\s*(?:\([^)]*\))?\s*:\s*ConversationEvent",
    re.MULTILINE,
)

EVENT_DISPATCH = re.compile(r"dispatch\(\s*ConversationEvent\.(\w+)")

# 声明行。刻意不匹配 `private` / `override`：
#   private   —— 编译器会报未使用，不属于这一类
#   override  —— 名字必然出现在父类型上，扫出来全是噪声
# ⚠️ `name` 取的是**最后一个**标识符，不是第一个。
#
# 因为**扩展成员**的声明长这样：
# ```kotlin
# val AsrState.isUsable: Boolean     // 名字是 isUsable，不是 AsrState
# fun EngineError.toUserMessage(): String
# ```
# 第一版的正则抓到的是 `AsrState` / `EngineError` —— 也就是**接收者**。
# 于是扫描器查的是「有没有人提到 AsrState」，那当然到处都有，
# 结论永远是「它被用着」⇒ **整个扩展成员这一层从来没被查过**。
#
# （这个洞是查 `AsrState.isUsable` 时撞出来的：grep 全仓库只有声明那一行，
#   而扫描器一声不响。）
DECL = re.compile(
    r"^(?P<indent>[ \t]*)"
    r"(?P<mods>(?:(?:public|internal|open|abstract|sealed|data|enum|value|annotation|inline|operator|suspend|lateinit|const|external)\s+)*)"
    r"(?P<kind>val|var|fun)\s+"
    r"(?P<qualified>[A-Za-z_][A-Za-z0-9_]*(?:\s*\.\s*[A-Za-z_][A-Za-z0-9_]*)*)"
)

# 打开一个 `{` 的「头部」算不算函数体 / lambda。
# 这一条是**整个脚本的关键**：只看缩进会把函数里的局部变量
# （`val window`、`var inString`、`val hit`…）全报成「没人用的成员」，
# 实测第一版报出 189 处，其中九成是局部变量 —— 那样输出没法用。
OPENS_FUNCTION = re.compile(r"\bfun\b|->|\bget\s*\(|\bset\s*\(|^\s*\{|=\s*\{|\bit\s*->")

# 「只写不读」那一类要用的声明匹配：**连 `private` / `override` 也要**。
#
# ⚠️ `DECL` 里**根本没有 `private`** —— 也就是说那句 `"private" not in mods`
# 是**死代码**：private 成员压根没被匹配到，而不是「匹配了再排除」。
# （这个发现是变异验证逼出来的：往类里加一个只写不读的 `private var`，
#   扫描器照样报「无新增」。）
#
# 为什么这一类必须包含它们：默认排除的理由是「编译器会报未使用」，
# 而那对**有人写、没人读**的字段**不成立** —— 实测往类里加一个
# `private var probe` 并赋值一次，`compileDebugKotlin` 的 13 条警告里
# 一条都没提它（赋值被当成了一次使用）。
# 真正会出问题的字段恰恰是 `private var` / `override var`。
DECL_ANY = re.compile(
    r"^(?P<indent>[ \t]*)"
    r"(?P<mods>(?:(?:public|private|protected|internal|open|abstract|sealed|data|enum|value|annotation|inline|operator|suspend|lateinit|const|external|override)\s+)*)"
    r"(?P<kind>val|var|fun)\s+"
    r"(?P<qualified>[A-Za-z_][A-Za-z0-9_]*(?:\s*\.\s*[A-Za-z_][A-Za-z0-9_]*)*)"
)


def strip_comments(src: str) -> str:
    """把注释内容换成空格，**保留换行**，所以行号与花括号计数都不受影响。

    ## 为什么必须做这件事（不是可选的优化）

    不剥注释的话，**「在 KDoc 里提一句这个名字」就能让扫描判它被用过了** ——
    实测就是这么发生的：给 4 个没人用的协议常量补了一段说明，
    它们立刻从报告里消失。那等于给门禁留了一个「写句注释就能闭嘴」的后门，
    而这个项目恰恰鼓励多写注释。

    注释是**描述**，不是**使用**。判据必须是代码里的引用。

    ## 为什么是逐字符扫描而不是两个正则

    正则版（先 `/* */` 再 `//`）会把**字符串里的 `//`** 当成注释起点，
    于是 `endpoint = "https://api.…"` 这行从 `//` 往后全被吃掉。
    这个仓库里 URL 字面量到处都是，所以必须按字符走一遍，
    知道自己在字符串里还是注释里。

    ⚠️ 字符串内容**保留**：`"${MessageType.SESSION_STARTED}"` 这种模板
    确实是对常量的引用，不该被当成「没人用」。
    """
    out: list[str] = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]

        if c == "/" and i + 1 < n and src[i + 1] == "/":
            while i < n and src[i] != "\n":
                out.append(" ")
                i += 1
            continue

        if c == "/" and i + 1 < n and src[i + 1] == "*":
            i += 2
            out.append("  ")
            while i < n and not (src[i] == "*" and i + 1 < n and src[i + 1] == "/"):
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            i += 2
            out.append("  ")
            continue

        if c in ('"', "'"):
            quote = c
            out.append(c)
            i += 1
            while i < n and src[i] != quote:
                if src[i] == "\\" and i + 1 < n:
                    out.append(src[i])
                    i += 1
                out.append(src[i])
                i += 1
            if i < n:
                out.append(src[i])
                i += 1
            continue

        out.append(c)
        i += 1

    return "".join(out)


def strip_strings_and_comments(line: str) -> str:
    """逐行再剥掉**字符串内容**，免得里面的花括号把深度算歪。

    `"${x}"` 这种模板是**成对**的，所以不处理也不会错；真正会算歪的是
    `"{"` 这类孤零零的花括号。
    注释在 [strip_comments] 里已经统一处理掉了，这里只负责字符串。
    """
    out = []
    i = 0
    n = len(line)
    while i < n:
        c = line[i]
        if c == '"' or c == "'":
            quote = c
            i += 1
            while i < n and line[i] != quote:
                if line[i] == "\\":
                    i += 1
                i += 1
            out.append(quote)
            out.append(quote)
        else:
            out.append(c)
        i += 1
    return "".join(out)


# 被别的文件引用时可能带前缀（`obj.name` / `Class.name`），所以两边都不加 \b 限制
def mentions(src: str, name: str) -> int:
    return len(re.findall(r"\b" + re.escape(name) + r"\b", src))


BASELINE = "tools/unwired-baseline.txt"


def read_baseline() -> set[str]:
    """读基线：每行 `<正斜杠路径>::<名称>`，`#` 开头是注释。"""
    if not os.path.exists(BASELINE):
        return set()
    entries: set[str] = set()
    with open(BASELINE, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#"):
                entries.add(line)
    return entries


def check_against_baseline(
    dead: list[tuple[str, int, str, str]],
    lonely_tag: list[tuple[str, int, str, str]],
    producerless: list[tuple[str, int, str, str]],
    write_only: list[tuple[str, int, str, str]],
) -> int:
    """CI 门禁：新增的「零消费者」声明会让构建失败。

    ## 为什么只守「新增」而不是要求零命中

    `TurnContext.kt` 那几个字段是**刻意保留**的设计残骸（注释里写明未实现），
    它们会永远出现在扫描结果里。要求零命中就等于逼着把这些注释删掉 ——
    那反而是把「注释不要说谎」这条纪律破坏了。

    所以用基线：已知的都记在案，**只拦新增**。

    ## 为什么「基线里过期了」也要失败

    条目过期 = 那东西被接上了（好事）。但如果只警告不失败，
    没人会回来删那一行，基线会慢慢变成一个「什么都能过」的白名单 ——
    那时它就再也拦不住任何东西了。删一行是几秒钟的事。
    """
    current = {
        f"{path}::{name}" for path, _, _, name in dead
    } | {
        f"{path}::{name}" for path, _, _, name in lonely_tag
    } | {
        f"{path}::{name}" for path, _, _, name in producerless
    } | {
        f"{path}::{name}" for path, _, _, name in write_only
    }
    baseline = read_baseline()

    added = sorted(current - baseline)
    stale = sorted(baseline - current)

    if not added and not stale:
        print(f"未接线扫描通过：{len(current)} 条已知项，无新增、无过期。")
        return 0

    if added:
        print(f"\n❌ 新增了 {len(added)} 处「声明了但没接线」：\n")
        for key in added:
            path, name = key.rsplit("::", 1)
            line = next(
                (i for p, i, _, n in dead + lonely_tag + producerless + write_only
                 if p == path and n == name),
                "?",
            )
            print(f"   {path}:{line}  {name}")
        print(
            "\n   要么接上它（找消费者），要么删掉它，\n"
            "   要么确认它是有意保留的（回文档确认）之后加进 "
            f"{BASELINE} 并写明理由。\n"
        )

    if stale:
        print(f"\n❌ 基线里有 {len(stale)} 条已经过期（那东西现在被接上了）：\n")
        for key in stale:
            print(f"   {key}")
        print(f"\n   删掉 {BASELINE} 里对应那几行。\n")

    return 1


def load(root: str) -> dict[str, str]:
    """读目录下所有 .kt，key 是**正斜杠**的相对路径。

    ⚠️ 路径必须归一化。`os.walk` 在 Windows 上给的是反斜杠，
    而基线文件（和 CI 上的 Linux runner）用的是正斜杠 ——
    不归一化的话，本地生成的基线到了 CI 上一条都匹配不上，
    表现是「所有已知项都变成新增项」，CI 全红而原因看不出来。
    """
    out: dict[str, str] = {}
    for dirpath, _, names in os.walk(root):
        for n in names:
            if n.endswith(".kt"):
                p = os.path.join(dirpath, n)
                with open(p, encoding="utf-8") as f:
                    # 读进来就剥掉注释：后面所有的计数与深度跟踪都基于
                    # 「没有注释的源码」。见 strip_comments 的说明 ——
                    # 注释是描述，不是使用。
                    out[p.replace(os.sep, "/")] = strip_comments(f.read())
    return out


def producerless_events(
    main_files: dict[str, str],
) -> list[tuple[str, int, str, str]]:
    """找出「有人处理、有人测，但 main 里没有任何地方发它」的事件。

    见 [EVENT_FILE] 上面那段说明。返回的形状与 [member_declarations] 一致，
    这样它可以走同一套基线比对。
    """
    src = main_files.get(EVENT_FILE)
    if src is None:
        return []

    dispatched = set(EVENT_DISPATCH.findall("\n".join(main_files.values())))

    rows: list[tuple[str, int, str, str]] = []
    for match in EVENT_DECL.finditer(src):
        name = match.group(1)
        if name in dispatched:
            continue
        # `load()` 读进来时就剥过注释了，而剥注释**保留换行**，
        # 所以行号可以直接从偏移量数出来。
        line = src[: match.start()].count("\n") + 1
        rows.append((EVENT_FILE, line, "event", name))
    return rows


def write_only_vars(
    main_files: dict[str, str],
) -> list[tuple[str, int, str, str]]:
    """找出「被赋值、但从来没有被读取」的 `var`。

    ## 为什么单独一类

    [DECL] 那套判据是「除声明外还有人提到它吗」—— 而**赋值也算提到**。
    于是这一类它看不见：

    ```kotlin
    private var audioSourceName: String = ""
    ...
    audioSourceName = describeSource(chosenSource)   // 提到了一次
    // 而没有任何地方读它
    ```

    症状与「声明了但没接线」一样：**值算出来了，而没有任何一行代码的行为会变。**

    实测（2026-09-18）：`AudioRecorder.actualSampleRateHz` 就是这么活了很久的 ——
    它的 KDoc 还写着「日志与调试面板都读它」，而界面从来没读过。
    于是「设备实际给了 48kHz」只存在于 logcat 里，而用户不会去翻 logcat。

    ## 判据

    一个名字的出现，如果**紧跟一个 `=`**（且不是 `==`），算「写」；否则算「读」。
    `NAME.value = x` 这种（写一个容器的内部）算「读」—— 宁可漏报也不要误报。

    ⚠️ 读取要在**全仓库**里找，不是只在声明那个文件里。
    第一版就踩了这个坑（和 [member_declarations] 的第一版同一个坑）：
    `KidsAiApplication.container` 被报成「没人读」——
    而它是在 `MainActivity` 与 `ForegroundService` 里读的。
    """
    all_lines: list[tuple[str, int, str]] = [
        (path, j, line)
        for path, src in main_files.items()
        for j, line in enumerate(src.split("\n"))
    ]

    rows: list[tuple[str, int, str, str]] = []
    for path, src in sorted(main_files.items()):
        # ⚠️ 必须 `include_non_public=True` —— 见 [member_declarations] 的说明。
        # 真正会出问题的字段恰恰是 `private var` / `override var`
        # （`AudioRecordRecorder.audioSourceName` 就是后者）。
        for line_no, kind, name in member_declarations(src, include_non_public=True):
            if kind != "var":
                continue

            read = any(
                name in line and not _is_assignment_only(line, name)
                for (other, j, line) in all_lines
                if not (other == path and j == line_no - 1)
            )
            if not read:
                rows.append((path, line_no, "var", name))
    return rows


def _is_assignment_only(line: str, name: str) -> bool:
    """这一行里 `name` 的每一处出现是不是都紧跟一个 `=`。"""
    for match in re.finditer(rf"\b{re.escape(name)}\b", line):
        if not re.match(r"\s*=(?!=)", line[match.end():]):
            return False
    return True


def member_declarations(
    src: str,
    include_non_public: bool = False,
) -> list[tuple[int, str, str]]:
    """文件里所有「不在函数体内」的 val/var/fun 声明，返回 (行号, kind, name)。

    @param include_non_public 连 `private` / `override` / `_` 开头的也一起返回。

    ## 为什么默认排除它们（以及为什么这个默认**不能**用在「只写不读」那一类）

    默认排除的理由是「编译器会报未使用」—— 这对**完全没人碰**的 private 成员成立。

    ⚠️ 但对**有人写、没人读**的那一类**不成立**：实测（2026-09-18）往类里加一个
    `private var probe` 并在别处赋值一次，`compileDebugKotlin` 的 13 条警告里
    **一条都没提它** —— 赋值被编译器当成了一次使用。

    所以 [write_only_vars] 必须传 `include_non_public=True`。
    这个参数是变异验证逼出来的：第一版直接复用了默认行为，
    于是新加的那一类**永远报 0 处** —— 包括它本来要抓的那个
    `AudioRecordRecorder.audioSourceName`（它是 `override var`）。
    """
    found: list[tuple[int, str, str]] = []
    open_stack: list[bool] = []  # 每层花括号：是函数体吗
    pending = ""                 # 跨行的头部（声明与 `{` 不在同一行时)
    pattern = DECL_ANY if include_non_public else DECL

    for i, raw in enumerate(src.split("\n"), 1):
        line = strip_strings_and_comments(raw)

        m = pattern.match(raw)
        # ⚠️ 判据是「**不在任何函数体里**」，不是「在顶层」。
        #
        # 第一版这里写的是 `not open_stack`（只认深度 0），于是**类成员整个漏掉** ——
        # 包括 `EncryptedApiKeyStore.available` 这个当时正要找的东西本身。
        # 变异验证抓到了它：往类里加一个没人用的字段，扫描照样报「无新增」。
        #
        # 正确条件：外层每一层花括号都不是函数/lambda 打开的。
        # 顶层(depth 0) → 栈空 → 通过
        # 类成员(depth 1) → 栈是 [False] → 通过
        # 函数内局部变量(depth ≥ 2) → 栈里有 True → 排除
        if m and not any(open_stack):
            # 扩展成员：`val AsrState.isUsable` 的名字是 `isUsable`。
            # 见 [DECL] 上面那段说明 —— 取第一个标识符会让整个扩展层漏检。
            name = m.group("qualified").split(".")[-1].strip()
            # 默认（只看公开成员）时跳过 `_` 开头的：那是私有后备字段
            # （`_state` / `_debug`），它们必然被读，报出来只是噪声。
            # ⚠️ 但「只写不读」那一类要连它们一起看。
            if include_non_public or not name.startswith("_"):
                found.append((i, m.group("kind"), name))

        # 逐字符扫花括号，维护栈
        head = pending + " " + line
        for ch in line:
            if ch == "{":
                open_stack.append(bool(OPENS_FUNCTION.search(head)))
            elif ch == "}":
                if open_stack:
                    open_stack.pop()
        pending = head if "{" not in line and "}" not in line else ""

    return found


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--only-dead", action="store_true", help="只看完全没人用的")
    ap.add_argument(
        "--check",
        action="store_true",
        help=f"与 {BASELINE} 比对，有新增或过期的条目就失败（CI 用）",
    )
    args = ap.parse_args()

    main_files = load(MAIN)
    test_files = load(TEST)
    if not main_files:
        print(f"没找到源文件（{MAIN}）—— 请在仓库根目录运行", file=sys.stderr)
        return 2

    all_main = "\n".join(main_files.values())
    all_test = "\n".join(test_files.values())

    dead: list[tuple[str, int, str, str]] = []       # 全仓库（含本文件）都没人用
    test_only: list[tuple[str, int, str, str]] = []  # main 里没人用，但测试在用
    lonely_tag: list[tuple[str, int, str, str]] = [] # testTag 常量，但没有任何测试用它
    producerless = producerless_events(main_files)   # 有人处理、有人测，但没人发
    write_only = write_only_vars(main_files)         # 被赋值，但从没被读过

    for path, src in sorted(main_files.items()):
        lines = src.split("\n")
        for i, kind, name in member_declarations(src):
            decl_line = lines[i - 1]

            # ⚠️ 判据是「**除了声明那一行**以外还有人提到它吗」。
            #
            # 第一版只数**别的文件**，于是把「在本文件里被调用」的成员
            # 全报了出来（`llmApiKeyStatusRes` 就在同一个文件的 composable 里
            # 被调用）—— 那些是假阳性，会让人白查一遍。
            total = mentions(all_main, name) - mentions(decl_line, name)
            in_test = mentions(all_test, name)

            if total > 0:
                # 生产路径上有人在用 —— 不是这一类问题。
                # 但如果它是 testTag 常量而测试里没人引用，那是另一种
                # 「声明了但没接线」：它的**唯一用途**就是被测试找到。
                if name.endswith("_TAG") and in_test == 0:
                    lonely_tag.append((path, i, kind, name))
                continue

            (test_only if in_test else dead).append((path, i, kind, name))

    if args.check:
        return check_against_baseline(dead, lonely_tag, producerless, write_only)

    def dump(title: str, rows: list[tuple[str, int, str, str]], note: str) -> None:
        print(f"\n{'=' * 70}\n{title}：{len(rows)} 处\n{'=' * 70}")
        print(note)
        by_file: dict[str, list[tuple[int, str, str]]] = collections.defaultdict(list)
        for p, i, kind, name in rows:
            by_file[p].append((i, kind, name))
        for p in sorted(by_file):
            print(f"\n  {p}")
            for i, kind, name in by_file[p]:
                print(f"      {i:>5}  {kind:5} {name}")

    dump(
        "完全没人用（含本文件）",
        dead,
        "⚠️ 这一组是真正的「声明了但没接线」。但**先别删** —— 回文档确认它是\n"
        "   死代码 / 被否决的方案 / 给外部用的扩展点，三者处理方式不同。\n"
        "   对每个候选做一次显式全仓库 grep，看到只有声明那一行才能删。\n"
        "   另外：private companion object 里的常量也会落进这里（那层的\n"
        "   private 在 companion 行上），逐个确认时留意。",
    )
    if not args.only_dead:
        dump(
            "有人处理、有人测，但 main 里没有任何地方发它",
            producerless,
            "⚠️ 这一类最像「活代码」：reducer 里有分支、测试里有用例，\n"
            "   于是扫描、lint、测试三关全过 —— 而那条分支永远不会被执行。\n"
            "   两种处理：补上生产者（如果它本来就该被发），\n"
            "   或者确认它是有意登记的（回文档确认）之后写进基线并说明理由。",
        )
        dump(
            "被赋值，但从来没有被读过",
            write_only,
            "⚠️ 判据：**如果这个值改了，哪一行代码的行为会变？** 答不上来就是没接线。\n"
            "   三种处理：补上那条线（通常是「送到界面上」）/ 删掉 / 确认是给外部用的。\n"
            "   实测：`AudioRecorder.actualSampleRateHz` 就是这样活了很久 ——\n"
            "   它的 KDoc 还写着「日志与调试面板都读它」，而界面从来没读过。",
        )
        dump(
            "testTag 常量，但没有任何测试引用它",
            lonely_tag,
            "⚠️ 这一类不是死代码（生产代码里挂着它），但它的**唯一用途**就是\n"
            "   被测试找到。没人找它 = 那个控件没有任何测试覆盖。\n"
            "   两种处理：补上测试（更好，说明确实该测），或者删掉这个标记。",
        )
        dump(
            "main 里没人用，但测试在用",
            test_only,
            "⚠️ 这一组要分清两种：\n"
            "   · 测试直接调的内部 API（正常，例如纯函数）\n"
            "   · **只有测试在用的功能** —— 生产路径上没有任何人调用它，\n"
            "     测试全绿而用户侧毫无变化。这一类才是要警惕的。",
        )

    print(f"\n合计 {len(dead)} 处完全没人用 + {len(lonely_tag)} 处没人测的标记 "
          f"+ {len(producerless)} 处没有生产者 + {len(write_only)} 处没人读 "
          f"+ {len(test_only)} 处只有测试在用。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
