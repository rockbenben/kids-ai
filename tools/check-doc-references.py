#!/usr/bin/env python3
"""文档里反引号引用的东西，必须真的存在。

## 为什么需要它

文档里到处是这种引用：
```text
`app/src/main/java/.../ConversationEngineImpl.kt`
`DefaultTtsEngineTest > 首块太慢而换了一家时，仍然要发 Started`
`python3 tools/scan-unwired.py --check`
```
它们是**声称**：声称那个文件在、那条用例在、那个脚本能跑。
而文件会被改名、用例会被重写、脚本会被合并 —— **改的时候没人会回来改文档**。

这类腐坏不报错、不抛异常，只是让读到的人照着做然后失败
（或者更糟：以为某条约束「有测试守着」，而那条测试早就不叫这个名字了）。

## 判据

| 引用形态 | 怎么核 |
| --- | --- |
| 看起来像路径的（含 `/` 且带已知扩展名） | 文件必须存在 |
| `XxxTest` | `app/src/test/**/XxxTest.kt` 必须存在 |
| `XxxTest > 用例名` | 那个类里必须有 `` fun `用例名` `` |
| `./gradlew :app:xxx` | 那个 task 必须能被解析（只查显式列出的那几个） |
| `python3 tools/x.py` | 那个脚本必须存在 |
| `npm run xxx`（在 backend/README） | `backend/package.json` 里必须有这个 script |

## 刻意**不**核的：类名

文档里还会出现 `AudioChunkBus` / `DirectOpenAiLlmProvider` 这种类名，
它们改名同样会让文档过期 —— 但**没有加这条判据**，因为试算过误报量：
把「反引号里的 CamelCase 标识符」拿去和「仓库里声明的类型名」比对，
一篇文档里 6 个候选有 5 个「找不到声明」，而其中 4 个是**平台名 / 函数 / 枚举值**：

```text
CopyOnWriteArrayList / ConcurrentModificationException   ← JDK 的
SettingsScreen                                          ← 是 composable 函数，不是类
SUSPEND / Started                                       ← 枚举值
```

⇒ 要让它可用，得再叠一张「平台名白名单 + 函数名 + 枚举值」的名单，
而那张名单本身会腐烂。**误报比漏报更伤**（会让人开始怀疑脚本然后忽略它），
所以这条判据的收益不抵它的噪声。

## 刻意**不**报的

- 明确说「不存在 / 已删除 / 不该有」的东西 —— 靠 `--allow` 列表显式登记
  （例如 `keystore.properties` 是 gitignore 的，本来就不该在仓库里）。
- 外部 URL、包名、类名（不带 `Test` 后缀的）、纯概念词。

用法：
```bash
python3 tools/check-doc-references.py           # 只报告
python3 tools/check-doc-references.py --check   # CI：有问题就退出码 1
```
"""

import json
import pathlib
import re
import sys

ROOT = pathlib.Path(".")

DOCS = [
    pathlib.Path("README.md"),
    pathlib.Path("backend/README.md"),
    pathlib.Path("docs/CODE-REVIEW.md"),
    pathlib.Path("docs/DEV-ENVIRONMENT.md"),
    pathlib.Path("docs/GIT-HISTORY-LOSS.md"),
    pathlib.Path("docs/REAL-DEVICE-CHECKLIST.md"),
    pathlib.Path("docs/THIRD-PARTY-NOTICES.md"),
    # ⚠️ DEFINITION-OF-DONE.md 也在这里 —— 两个脚本**各管一半**：
    #   `check-dod-claims.py` 核的是「用例**数**」（「`XxxTest` N 个」）
    #   本脚本核的是「用例**名**」（「`XxxTest > 用例名`」）
    # 不重叠，所以两份都要跑。（它引用了大量用例名，正是最容易腐烂的地方。）
    pathlib.Path("docs/DEFINITION-OF-DONE.md"),
    pathlib.Path("docs/EXPERIENCE-BLOG.md"),
    pathlib.Path("docs/ENGINEERING-DETAILS.md"),
    pathlib.Path("docs/RELEASE-READINESS.md"),
    pathlib.Path("docs/PRIVACY.md"),
]

# 扩展名：只有带这些后缀的才当成「路径」去核，避免把 `Foo.kt` 之外的词误判
PATH_EXT = {".kt", ".py", ".js", ".md", ".json", ".toml", ".sh", ".xml", ".gradle", ".kts", ".yml", ".yaml"}

# 有意不存在的东西（明确登记，而不是靠启发式放过）
ALLOW_MISSING = {
    "keystore.properties",  # 已 gitignore；文档里正是教用户**去创建**它
    "release.jks",          # 同上，签名材料不进仓库
}

# 文档里会出现的、但不是本仓库文件的路径（上游/第三方/设备上的路径）
ALLOW_PREFIX = (
    "/", "~/", "C:", "D:", "http", "assets/", "res/",  # 绝对路径 / URL / 打包内路径
)


def rel(p: pathlib.Path) -> str:
    return p.as_posix()


def collect_doc_tokens():
    """产出 [(文档, 行号, token)]。

    ⚠️ **两种都要扫**，缺一种就会漏掉一半：
    ```text
    行内反引号   `tools/scan-unwired.py`        ← 叙述里提到某个文件
    围栏代码块   ```bash
                 python3 tools/scan-unwired.py  ← 用户会照着敲的命令
                 ```
    ```
    第一版只扫了行内反引号 —— 于是**所有命令都漏掉了**，
    连「把脚本名改掉」这种明显断掉的引用都验不出来（自检时发现的）。
    """
    for doc in DOCS:
        if not doc.exists():
            continue
        lines = doc.read_text(encoding="utf-8").splitlines()
        in_fence = False
        for i, line in enumerate(lines, 1):
            if line.lstrip().startswith("```"):
                in_fence = not in_fence
                continue
            if in_fence:
                # 围栏块里：整行当成一个候选（顺带剥掉行尾注释）
                candidate = line.split("#")[0].strip() if not line.lstrip().startswith("#") else ""
                if candidate:
                    yield doc, i, candidate, "fence"
                continue
            for m in re.finditer(r"`([^`\n]+)`", line):
                yield doc, i, m.group(1).strip(), "inline"
            # Markdown 的图片/链接目标也要核：图片改名了，博客上就是一个破图，
            # 而**没有任何东西会报错**（Markdown 渲染器不会因为找不到图而失败）。
            for m in re.finditer(r"\]\(([^)\s]+)\)", line):
                yield doc, i, m.group(1).strip(), "link"


def test_classes():
    """测试类名 -> 文件路径。"""
    out = {}
    for p in pathlib.Path("app/src/test").rglob("*Test.kt"):
        out[p.stem] = p
    for p in pathlib.Path("backend/test").rglob("*.test.js"):
        out[p.name[: -len(".test.js")]] = p
    return out


def test_cases():
    """测试类名 -> 用例名集合。"""
    out = {}
    for p in pathlib.Path("app/src/test").rglob("*Test.kt"):
        names = re.findall(r"fun `([^`]+)`", p.read_text(encoding="utf-8"))
        out[p.stem] = set(names)
    for p in pathlib.Path("backend/test").rglob("*.test.js"):
        text = p.read_text(encoding="utf-8")
        out[p.name[: -len(".test.js")]] = set(re.findall(r"test\(\s*'([^']+)'", text))
    return out


def gradle_tasks():
    text = pathlib.Path("app/build.gradle.kts").read_text(encoding="utf-8")
    return set(re.findall(r'tasks\.register(?:<[^>]*>)?\(\s*"([^"]+)"', text))


def backend_scripts():
    pkg = pathlib.Path("backend/package.json")
    if not pkg.exists():
        return set()
    return set(json.loads(pkg.read_text(encoding="utf-8")).get("scripts", {}))


GRADLE_TASKS = {
    "assembleDebug", "assembleRelease", "assembleDebugAndroidTest",
    "testDebugUnitTest", "lintDebug", "clean", "build", "tasks",
    "installDebug", "connectedDebugAndroidTest",
    # AGP 自动生成的聚合 task（源码里没有 tasks.register，但确实能跑）
    "lint", "lintRelease", "test", "testDebugUnitTest", "testReleaseUnitTest",
    # AAB（Play 要的产物形态，也是 AGP 生成的）
    "bundleDebug", "bundleRelease",
}


def resolves(doc: pathlib.Path, token: str) -> bool:
    """文档里的路径能不能落到一个真实文件上。

    ⚠️ 三种解析方式，缺一不可：
    ```text
    ① 相对**文档所在目录**（`backend/README.md` 里的 `src/metrics.js`）
    ② 相对**仓库根**（`README.md` 里的 `app/src/main/.../Foo.kt`）
    ③ 只写**文件名**（`network/MessageProtocol.kt` 这种从别处指过来的简写）——
       要求全仓库唯一命中，否则不算
    ```
    只做 ① 会漏掉根目录文档，只做 ② 会漏掉子目录文档，
    不做 ③ 会逼着每处引用都写成全路径（那既不现实，也没必要）。
    """
    # 构建产物（`app/build/...`）只有构建之后才存在，而且随时会被清掉 ——
    # 文档里提到它们是在教用户「去哪儿找」，不是在声称仓库里有这个文件。
    if token.startswith("build/") or "/build/" in token or token.startswith("app/build/"):
        return True
    for base in (doc.parent, ROOT):
        if (base / token).exists():
            return True
    name = pathlib.PurePosixPath(token).name
    hits = [q for q in ROOT.rglob(name) if "node_modules" not in q.as_posix() and "build/" not in q.as_posix()]
    return len(hits) == 1


def match_case(actual: set, quoted: str):
    """文档里引的用例名，在真实用例里找得到吗？返回 None 表示找得到。

    ⚠️ **允许「唯一前缀」**，这不是放水，是那套文档的**有意风格**：
    真实用例名普遍长这样

    ```text
    基础等待对齐实时语音助手的量级 —— 不再靠「等得久」防抢话
    ^^^^^^^^^^^^^^^^^^^^^^^^^^ 文档只引到这里
    ```

    `——` 后面那句是**给读代码的人**的说明，放进文档表格会把表撑爆。
    只引前缀**仍然可追溯**（照着 grep 能找到），所以判据是：
    ```text
    精确命中         → 好
    唯一前缀命中     → 好（本文档的风格）
    前缀命中多条     → 报「不唯一」—— 读者不知道该去看哪一条
    一条都不命中     → 报——用例改名或删掉了
    ```
    这样仍然抓得住真正的腐烂（改名/删除），只是不跟「只引前缀」较劲。
    """
    if quoted in actual:
        return None
    prefixed = [name for name in actual if name.startswith(quoted)]
    if len(prefixed) == 1:
        return None
    if len(prefixed) > 1:
        return f"引的「{quoted}」能匹配到 {len(prefixed)} 条用例，读者不知道是哪一条"
    return "没有这条用例（改名了？还是删了？）"


def is_path_like(token: str) -> bool:
    if token.startswith(ALLOW_PREFIX):
        return False
    if " " in token or "\n" in token:
        return False
    suffix = pathlib.PurePosixPath(token).suffix
    if suffix not in PATH_EXT:
        return False
    # 至少要像「文件」，不是纯概念：带扩展名就够了
    return True


def main():
    check = "--check" in sys.argv
    classes = test_classes()
    cases = test_cases()
    tasks = gradle_tasks()
    scripts = backend_scripts()

    problems = []
    seen = set()

    for doc, line, token, kind in collect_doc_tokens():
        key = (doc.as_posix(), token)
        if key in seen:
            continue

        # ---- 1. 测试用例名：`XxxTest > 用例名` ----
        # ⚠️ 测试类 / 用例名**只对行内引用生效**。
        #
        # 围栏块里出现 `XxxTest > 用例名 FAILED` 那种，是**贴出来的失败日志**
        # （DoD 里就有一段「当时 CI 报的是：」）—— 那是历史记录，不是引用。
        # 对它报错等于逼着人改写历史。
        m = re.match(r"^(\w+Test)\s*>\s*(.+)$", token) if kind == "inline" else None
        if m:
            cls, case = m.group(1), m.group(2).strip()
            seen.add(key)
            if cls not in classes:
                problems.append((doc, line, token, f"测试类 {cls} 不存在"))
            else:
                why = match_case(cases.get(cls, set()), case)
                if why:
                    problems.append((doc, line, token, f"{cls}：{why}"))
            continue

        # ---- 2. 测试类名 ----
        # ⚠️ 排除两类误报：
        #   - `XxxTest` 是文档里的**占位符**（「子集声称要写成「XxxTest 里 N 个」」）
        #   - `assembleDebugAndroidTest` 这类是 **gradle task 名**，不是测试类
        if kind == "inline" and re.fullmatch(r"[A-Z]\w*Test", token) \
                and token != "XxxTest" and token not in GRADLE_TASKS:
            seen.add(key)
            if token not in classes:
                problems.append((doc, line, token, "测试类不存在"))
            continue

        # ---- 2b. Markdown 链接 / 图片 ----
        if kind == "link":
            seen.add(key)
            if token.startswith(("http://", "https://", "mailto:", "#")):
                continue
            target = token.split("#")[0]
            if not target:
                continue
            if not (doc.parent / target).exists() and not (ROOT / target).exists():
                problems.append((doc, line, token, "链接/图片指向的文件不存在"))
            continue

        # ---- 3. 路径 ----
        if is_path_like(token):
            seen.add(key)
            name = pathlib.PurePosixPath(token).name
            if name in ALLOW_MISSING:
                continue
            if not resolves(doc, token):
                problems.append((doc, line, token, "文件不存在"))
            continue

        # ---- 4. gradle task ----
        m = re.match(r"^\./gradlew\s+(:[\w:]+)$", token)
        if m:
            seen.add(key)
            task = m.group(1)
            short = task.rsplit(":", 1)[-1]
            # 只核我们自己注册的 task；gradle 内置的那些不查
            if short in tasks:
                continue
            if short in GRADLE_TASKS:
                continue
            problems.append((doc, line, token, f"没有这个 task（也不是内置的）"))
            continue

        # ---- 5. python 脚本 ----
        m = re.match(r"^python3?\s+(tools/[\w./-]+\.py)", token)
        if m:
            seen.add(key)
            if not (ROOT / m.group(1)).exists():
                problems.append((doc, line, token, f"{m.group(1)} 不存在"))
            continue

        # ---- 6. npm script（只在 backend 文档里出现）----
        m = re.match(r"^npm run ([\w:-]+)$", token)
        if m:
            seen.add(key)
            if m.group(1) not in scripts:
                problems.append((doc, line, token, f"package.json 里没有这个 script"))
            continue

    if not problems:
        print(f"文档里的引用全部有效（核了 {len(seen)} 条）。")
        return 0

    print("=" * 78)
    print(f"⚠️  {len(problems)} 条引用指向不存在的东西")
    print("=" * 78)
    current = None
    for doc, line, token, why in problems:
        if doc != current:
            print(f"\n{doc}")
            current = doc
        print(f"  L{line:<5} {token}")
        print(f"         └─ {why}")
    print(
        "\n修法：能指向真实存在的就指过去；指向已经不存在的东西就**删掉**，"
        "并在原处写清「它曾经是什么 / 为什么没了」——\n"
        "      直接删掉而不留说明的话，下一个人会以为这里本来就该什么都没有。"
    )
    return 1 if check else 0


if __name__ == "__main__":
    sys.exit(main())
