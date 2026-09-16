#!/usr/bin/env python3
"""关键约束的变异验证。

规矩（见 memory/RULES-CASES §18）：
- 每个变异都带**足够上下文**，不能用 `replace(x, y, 1)` 撞到别处；
- 还原之后必须 **grep 一遍那两行**，确认真的还原了；
- 每个变异都要指定「哪条用例应当变红」—— 全绿说明那个约束没被守住。

⚠️ 报「未被抓住」时，先分清两种可能：
```text
① 那个约束真的没有测试守着      → 补测试
② 筛的用例**没覆盖那个分支**    → 改筛的类，或把用例的分支穷举掉
```
两种情况修法不同。实测踩过②：一条隐私守卫只调了 `INTERRUPT` 分支，
而变异改的恰好是 `IGNORE` —— 于是「未被抓住」，看起来像①。

⚠️⚠️ **不要在本脚本运行期间另起一个构建**（也不要在别的构建跑着时运行本脚本）。
它直接改**共享的源码树**，而 gradle 也在读同一棵树、用同一个 `build/` ——
两边叠在一起时，那个构建会编到变异版本，报出**看起来像真缺陷的失败**。
实测踩过：全量测试在后台跑着时跑了一个变异，结果
`StartChatDestinationTest > 已授权时直接去对话页 FAILED` ——
而源码本身是对的，只是那一刻被改成了变异版。
**看到「刚改过的测试突然红了」时，先问「是不是有另一个构建在跑」。**

用法：
```bash
python3 tools/mutate.py          # 全量（二十几个变异，约 15 分钟）
python3 tools/mutate.py 隐私     # 只跑名字里含「隐私」的
```
"""
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BACKUP = os.path.join(ROOT, "build", "mutation-backup")

ENGINE = "app/src/main/java/io/github/rockbenben/kidsai/conversation/ConversationEngineImpl.kt"
JUDGE = "app/src/main/java/io/github/rockbenben/kidsai/conversation/BargeInJudge.kt"
CONFIG = "app/src/main/java/io/github/rockbenben/kidsai/conversation/ConversationConfig.kt"
CLASSIFIER = "app/src/main/java/io/github/rockbenben/kidsai/classifier/RuleBasedSpeechClassifier.kt"
TURN_CONFIG = "app/src/main/java/io/github/rockbenben/kidsai/turn/TurnConfig.kt"
REALTIME = "app/src/main/java/io/github/rockbenben/kidsai/realtime/RealtimeConversationEngine.kt"
REDUCER = "app/src/main/java/io/github/rockbenben/kidsai/conversation/ConversationReducer.kt"
SWITCHING = "app/src/main/java/io/github/rockbenben/kidsai/conversation/SwitchingConversationEngine.kt"
ASR_PROVIDER = "app/src/main/java/io/github/rockbenben/kidsai/asr/RemoteAsrProvider.kt"
PROTOCOL = "app/src/main/java/io/github/rockbenben/kidsai/network/MessageProtocol.kt"
ROUTES = "app/src/main/java/io/github/rockbenben/kidsai/ui/navigation/Routes.kt"
TTS_ENGINE = "app/src/main/java/io/github/rockbenben/kidsai/tts/DefaultTtsEngine.kt"

MUTATIONS = [
    # -----------------------------------------------------------------------
    # 伪双工（2026-09-18）
    # -----------------------------------------------------------------------
    dict(
        name="判据恒为「要停」（词表失效）",
        path=JUDGE,
        old="        if (text in fillerWords) return BargeInVerdict.IGNORE",
        new="        if (false) return BargeInVerdict.IGNORE",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="判据恒为「忽略」（打断失效）",
        path=JUDGE,
        old="        return BargeInVerdict.INTERRUPT\n    }",
        new="        return BargeInVerdict.IGNORE\n    }",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="去掉第二关（声音分类）",
        path=ENGINE,
        old="        if (!classification.canTriggerResponse) {",
        new="        if (false) {",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="去掉「晚回来的最终结果」那一次清理",
        path=ENGINE,
        old="                if (ignoredSegmentNeedsCleanup) {\n                    ignoredSegmentNeedsCleanup = false\n                    turnMutex.withLock { turnDetector.reset() }\n                }",
        new="                if (ignoredSegmentNeedsCleanup) {\n                    ignoredSegmentNeedsCleanup = false\n                }",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="忽略那一刻不清 TurnDetector",
        path=ENGINE,
        old="        turnMutex.withLock { turnDetector.reset() }\n        ignoredSegmentNeedsCleanup = true",
        new="        ignoredSegmentNeedsCleanup = true",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="打断时不真的停 TTS",
        path=ENGINE,
        old="        if (interrupted) {\n            ttsEngine.stop()",
        new="        if (interrupted) {\n            // ttsEngine.stop()",
        expect="conversation.BargeInTest",
    ),
    dict(
        name="去掉跨包校验（兜底阈值 vs 打断门槛）",
        path=CONFIG,
        old="        require(bargeInUnknownSpeechMs > vad.aiSpeakingMinSpeechMs) {",
        new="        require(true) {",
        expect="conversation.ConversationConfigTest",
    ),
    dict(
        name="分类器的依据里嵌回原文（隐私）",
        path=CLASSIFIER,
        old='            "有识别文本（${normalized.length} 字），按「在跟 AI 说话」处理",',
        new='            "有识别文本，按「在跟 AI 说话」处理：「${normalized.take(20)}」",',
        expect="ui.component.DiagnosticsPrivacyTest",
    ),
    dict(
        name="打断依据里嵌回原文（隐私）",
        path=JUDGE,
        old='                "整串命中填充/附和词表（${text.length} 字）—— 忽略，让 AI 说完"',
        new='                "「${text.take(20)}」是填充/附和词 —— 忽略，让 AI 说完"',
        expect="ui.component.DiagnosticsPrivacyTest",
    ),

    # -----------------------------------------------------------------------
    # 回合等待的规范下限（2026-09-19）
    #
    # 规范 §21 / §102 要求 6：「短于 700ms 的静音不要结束 turn」。
    # 实现里 END 最早出现在 baseSilenceTimeoutMs —— 所以把它调到 700 以下
    # 就会**静默**破坏那条规范，而所有旧用例都还是绿的（「快了一点」看不出来）。
    # -----------------------------------------------------------------------
    dict(
        name="回合等待调到规范下限以下（700ms）",
        path=TURN_CONFIG,
        old="    val baseSilenceTimeoutMs: Long = 800,",
        new="    val baseSilenceTimeoutMs: Long = 600,",
        expect="turn.TurnTimingSpecTest",
    ),

    # -----------------------------------------------------------------------
    # 规范里给**区间**的那几条（2026-09-19）
    #
    # 规范写「300~500ms」时，它约束的不是某一个值，而是「不许出这个区间」——
    # 而那句话没有任何东西守着。调出去的代价都是实在的（见字段注释），
    # 但调出去之后不会有任何测试变红，只会「感觉不太对」。
    # -----------------------------------------------------------------------
    dict(
        name="pre-roll 调出规范的 300~500ms",
        path=CONFIG,
        old="    val preRollMs: Long = 400,",
        new="    val preRollMs: Long = 800,",
        expect="conversation.ConversationConfigTest",
    ),

    # -----------------------------------------------------------------------
    # 丢块告警那条线（2026-09-19）
    #
    # 计数器写进 `_debug` 却**不刷新降级列表**的话，横幅要等到下一个无关事件
    # 才顺带被推上去。而 `audioDropMessage` 那个纯函数一直有测试、一直全绿 ——
    # 纯函数测试看不见「有没有人调它」。
    # -----------------------------------------------------------------------
    dict(
        name="丢块数变了却不刷新降级列表",
        path=ENGINE,
        old="                    if (dropped != previousDropped) refreshDegradations()",
        new="                    if (false) refreshDegradations()",
        expect="conversation.AudioDiagnosticsVisibilityTest",
    ),
    dict(
        name="块长不跟采集器走（写死 20）",
        path=ENGINE,
        old="            chunkMs = audioRecorder.chunkDurationMs,\n            vadProvider = vadEngine.name,",
        new="            chunkMs = 20,\n            vadProvider = vadEngine.name,",
        expect="conversation.AudioDiagnosticsVisibilityTest",
    ),

    # -----------------------------------------------------------------------
    # 「0 与 null 撞车」（2026-09-19，本项目第四次）
    #
    # `asrConfidence` 是 `Float?`，`null` = 「这条路给不出」。
    # 拿 0f 顶替它的话，面板上会出现一个**编出来的测量结果** ——
    # 而那句「显示成「-」而不是 0.000」正是那个字段 KDoc 明令禁止的。
    # -----------------------------------------------------------------------
    dict(
        name="新会话把置信度写成 0f 而不是 null",
        path=ENGINE,
        old="                    asrConfidence = null,",
        new="                    asrConfidence = 0f,",
        expect="conversation.AsrConfidenceSemanticsTest",
    ),
    dict(
        name="识别结果给不出置信度时顺手填 0f",
        path=ENGINE,
        old="                asrConfidence = result.confidence,",
        new="                asrConfidence = result.confidence ?: 0f,",
        expect="conversation.AsrConfidenceSemanticsTest",
    ),

    # -----------------------------------------------------------------------
    # 「上游/第三方的报错原文不能到用户眼前」（2026-09-19）
    #
    # 那句话会 1) 红字显示在会话界面上 2) 经 `lastError` 进
    # 「复制诊断信息」（用户要**贴出去**的）。而第三方的错误里经常回显密钥。
    #
    # ⚠️ 同一类缺陷在**三个层**各出现过一次（客户端直连 LLM 早就想到、
    # 后端漏了、客户端实时漏了）—— 所以四个落点各留一个变异。
    # 后端那个（`backend/src/providers/llm.js`）是 JS，不在这个脚本里，
    # 它的守卫在 `backend/test/llm-openai.test.js`。
    # -----------------------------------------------------------------------
    dict(
        name="实时服务端报错直接回显原文",
        path=REALTIME,
        old="                fail(realtimeFailureText(event.message))",
        new="                fail(event.message)",
        expect="realtime.RealtimeConversationEngineTest",
    ),
    dict(
        name="实时引擎启动失败时回显异常原文",
        path=REALTIME,
        old='                fail("启动失败（${t::class.java.simpleName}）—— 去「设置 → 实时语音」看看这一栏")',
        new='                fail("启动失败：${t.message ?: t::class.java.simpleName}")',
        expect="realtime.RealtimeConversationEngineTest",
    ),
    dict(
        name="reducer 把异常原文当成用户文案",
        path=REDUCER,
        old='                    else -> "出了一点小问题（${t::class.java.simpleName}）"',
        new='                    else -> t.message ?: "出了一点小问题"',
        expect="conversation.ConversationReducerTest",
    ),
    dict(
        name="切换引擎启动失败时回显异常原文",
        path=SWITCHING,
        old='                "启动失败（${t::class.java.simpleName}）—— 去「设置」里看看这一栏配好了没有",',
        new='                "启动失败：${t.message ?: t::class.java.simpleName}",',
        expect="conversation.SwitchingConversationEngineTest",
    ),

    # -----------------------------------------------------------------------
    # 服务端报错的**归属**（2026-09-19）
    #
    # 三个 Remote*Provider 共用同一条 WebSocket，照单全收的话，
    # 一条 LLM 的报错会被显示成「孩子说的话识别不出来」，
    # 并把用户指去改「设置 → 语音识别」—— **归因和出路都指错方向**。
    # -----------------------------------------------------------------------
    dict(
        name="ASR 把别的层的报错也当成自己的",
        path=ASR_PROVIDER,
        old="            if (ownerOf(error.code) == ServerErrorOwner.Asr) {",
        new="            if (true) {",
        expect="asr.RemoteAsrProviderTest",
    ),
    dict(
        name="认不出来的 code 猜一个归属",
        path=PROTOCOL,
        old="    else -> ServerErrorOwner.Unknown\n}",
        new="    else -> ServerErrorOwner.Asr\n}",
        expect="network.MessageProtocolTest",
    ),

    # -----------------------------------------------------------------------
    # 「开始聊天」的去向（2026-09-19）
    #
    # 原来那一行是无条件跳权限页，再靠权限页自己往下走 —— 功能没错，
    # 但**已经授权的人每次开始都会先看到一眼权限页**。
    # -----------------------------------------------------------------------
    # -----------------------------------------------------------------------
    # TTS 首块超时 → 换一家（2026-09-19）
    #
    # 那条路上**一个字节都还没送出去**，所以不能置「出过声」；
    # 而超时又必须按「这一家」算，否则第二家会被立刻判死。
    # 两条必须一起守 —— 只修一条比不修更糟。
    # -----------------------------------------------------------------------
    dict(
        name="首块超时也把「出过声」置上（换一家后 Started 再也不发）",
        path=TTS_ENGINE,
        old='''                        throw EngineException(EngineError.TtsFailed)
                    }
                    turn.firstChunkSeen = true''',
        new='''                        turn.firstChunkSeen = true
                        throw EngineException(EngineError.TtsFailed)
                    }
                    turn.firstChunkSeen = true''',
        expect="tts.DefaultTtsEngineTest",
    ),
    dict(
        name="首块超时按「这一句」算（第二家会被立刻判死）",
        path=TTS_ENGINE,
        old="        val firstAudioDeadline = attemptStartedAt + config.firstAudioTimeoutMs",
        new="        val firstAudioDeadline = turn.startedAt + config.firstAudioTimeoutMs",
        expect="tts.DefaultTtsEngineTest",
    ),
    dict(
        name="已授权也照样跳权限页（旧的闪烁行为）",
        path=ROUTES,
        old="    if (permissionGranted) Routes.CONVERSATION else Routes.PERMISSION",
        new="    Routes.PERMISSION",
        expect="ui.navigation.StartChatDestinationTest",
    ),
]

JAVA_HOME = "/c/Program Files/Android/Android Studio/jbr"
ANDROID_HOME = "/c/Users/Administrator/AppData/Local/Android/Sdk"

# ⚠️ 必须点名 **Git Bash**。
#
# `bash` 在这个 shell 里解析到的是 `C:\Windows\System32\bash.exe`（WSL），
# 而沙箱把 `wsl.exe` 列进了程序黑名单 —— 报错是
# 「PROGRAM BLOCKED BY SECURITY POLICY」，看起来像脚本写错了。
GIT_BASH = r"C:\Program Files\Git\bin\bash.exe"


def run_tests(test_filter):
    env = dict(os.environ)
    env["JAVA_HOME"] = JAVA_HOME
    env["ANDROID_HOME"] = ANDROID_HOME
    # ⚠️ `gradlew` 是 shell 脚本，Windows 上的 python 直接 exec 它会报
    # `WinError 193 不是有效的 Win32 应用程序` —— 所以过一层 bash。
    cmd = (
        f'JAVA_HOME="{JAVA_HOME}" ANDROID_HOME="{ANDROID_HOME}" '
        f'./gradlew :app:testDebugUnitTest '
        f'--tests "io.github.rockbenben.kidsai.{test_filter}" --console=plain'
    )
    proc = subprocess.run(
        [GIT_BASH, "-c", cmd],
        cwd=ROOT, env=env, capture_output=True, text=True,
        # ⚠️ 必须给 encoding + errors：Gradle 在中文 Windows 上会吐 GBK，
        # 默认的严格 utf-8 解码会在**读输出的线程里**抛 UnicodeDecodeError，
        # 而那个异常不会让 subprocess.run 失败 —— 它只是让 stdout 变成 None，
        # 然后在下一行报一个与真相毫无关系的 TypeError。
        encoding="utf-8", errors="replace",
    )
    out = (proc.stdout or "") + (proc.stderr or "")
    failed = [ln for ln in out.splitlines() if " FAILED" in ln and ">" in ln]
    return proc.returncode, failed, out


def main():
    # 可选：只跑名字里含某个词的变异（改完一个用例之后不想等八分钟时用）。
    only = sys.argv[1] if len(sys.argv) > 1 else None
    mutations = [m for m in MUTATIONS if not only or only in m["name"]]
    if not mutations:
        print(f"没有名字含「{only}」的变异")
        return 1

    shutil.rmtree(BACKUP, ignore_errors=True)
    os.makedirs(BACKUP, exist_ok=True)

    paths = sorted({m["path"] for m in mutations})
    for p in paths:
        dst = os.path.join(BACKUP, p.replace("/", "__"))
        shutil.copy2(os.path.join(ROOT, p), dst)

    results = []
    try:
        for m in mutations:
            full = os.path.join(ROOT, m["path"])
            src = open(full, encoding="utf-8").read()
            if src.count(m["old"]) != 1:
                results.append((m["name"], "SKIP", f"锚点命中 {src.count(m['old'])} 次，不唯一"))
                continue
            open(full, "w", encoding="utf-8").write(src.replace(m["old"], m["new"], 1))

            code, failed, out = run_tests(m["expect"])
            if code == 0:
                results.append((m["name"], "★ 未被抓住", "全绿 —— 这个约束没有测试守着"))
            else:
                names = [f.split(">")[-1].strip() for f in failed]
                results.append((m["name"], "被抓住", f"{len(failed)} 条变红：" + "; ".join(names[:3])))

            # 还原 + 确认还原干净
            shutil.copy2(os.path.join(BACKUP, m["path"].replace("/", "__")), full)
            restored = open(full, encoding="utf-8").read()
            if m["old"] not in restored:
                results.append((m["name"], "!! 还原失败", "锚点没回来，请手工检查"))
    finally:
        for p in paths:
            shutil.copy2(os.path.join(BACKUP, p.replace("/", "__")), os.path.join(ROOT, p))

    print("\n===== 变异验证结果 =====")
    for name, verdict, detail in results:
        print(f"[{verdict}] {name}\n    {detail}")
    bad = [r for r in results if r[1] not in ("被抓住",)]
    print(f"\n{len(results) - len(bad)}/{len(results)} 个变异被测试抓住")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
