package io.github.rockbenben.kidsai.turn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方案 §21「第一版 Turn Detector 规则」里**时间档位**那部分的逐条对照。
 *
 * 单独建一个文件，是因为这一节有一个特殊形状：**规范里写的时间表和实际实现
 * 不一样，而其中只有一条是「刻意偏离」，另一条是「硬下限、必须守住」**。
 * 混在一起的话，下一个人分不清该动哪一条。
 *
 * ```text
 * 规范 §21 的时间表（原文）
 *   短静音 < 700ms      → 不处理
 *   700 ~ 1500ms        → POSSIBLE_END
 *   > 1500ms            → 进一步判断（语义未完成 → WAIT / 完整 → END）
 *
 * 规范 §102 要求 6
 *   短于 700ms 的静音不要结束 turn
 *
 * 实际实现（默认值见 TurnConfig）
 *   短静音 < shortSilenceMs          → WAIT（不处理）        ✅ 满足
 *   shortSilenceMs ~ baseSilenceTimeoutMs → POSSIBLE_END      ✅ 满足
 *   ≥ baseSilenceTimeoutMs           → 语义判断 → WAIT / END  ⚠️ **提前了**（刻意）
 * ```
 * 「提前」这一条是**真机反馈驱动的刻意偏离**（用户要「不要总是等着」），
 * 记在 `docs/DEFINITION-OF-DONE.md` 的「刻意偏离规范的地方」那张表里。
 */
class TurnTimingSpecTest {

    /** 模拟「孩子说完这句话之后一直静音」，返回静音到 [silenceMs] 时的判定。 */
    private fun judgeAfterSilence(
        detector: TurnDetector,
        text: String,
        silenceMs: Long,
    ): TurnEvaluation = runBlocking {
        detector.reset()
        detector.onSpeechStarted()
        detector.onFinalText(text)
        detector.onSilence(silenceMs)
    }

    // -----------------------------------------------------------------------
    // 硬下限：不许在 700ms 之前结束
    // -----------------------------------------------------------------------

    @Test
    fun `方案 21 要求 6 —— 短于 700ms 的静音不要结束 turn`() {
        // ⚠️ 这条**今天成立，但此前没有任何东西守着**。
        //
        // 而真机反馈一直在往「更快」的方向推（回合等待从 1800 缩到 800），
        // 下一次有人把它调到 700 以下时，规范的这条硬下限就被**静默**破坏了
        // —— 所有用例还是绿的，因为「快了一点」在断言上看不出来。
        //
        // 扫**全部** 0..699ms，而不是挑一个点：END 最早出现在哪一毫秒
        // 是由 `baseSilenceTimeoutMs` 决定的，挑点的话改小了也不一定踩到。
        //
        // 输入刻意用**最容易被判成说完了**的那种（带句号的完整句）——
        // 如果连它都不会在 700ms 前结束，别的输入更不会。
        val detector = DefaultTurnDetector()

        for (silenceMs in 0L until HARD_FLOOR_MS) {
            val evaluation = judgeAfterSilence(detector, "我今天特别开心。", silenceMs)
            assertNotEquals(
                "静音 ${silenceMs}ms 就判了 END —— 规范 §21 / §102 要求 6 明确不许" +
                    "（< 700ms 不要结束 turn）。当前 reason=${evaluation.reason}",
                TurnDecision.END,
                evaluation.decision,
            )
        }
    }

    @Test
    fun `硬下限在 700ms 那一刻刚好可以被越过`() {
        // 反面：上面那条如果写成「永远不 END」也能过 —— 那样 TurnDetector
        // 就彻底不工作了，而断言看起来一模一样。
        //
        // 判据：**到了下限，完整句必须能结束**（否则 AI 永远不说话）。
        val detector = DefaultTurnDetector()

        val atFloor = judgeAfterSilence(detector, "我今天特别开心。", HARD_FLOOR_MS)

        // 700ms 落在 baseSilenceTimeoutMs 之前（默认 800），所以这时最多
        // 是 POSSIBLE_END；但**不能是 WAIT** —— 那说明连「可能说完」都没到。
        assertTrue(
            "静音 700ms 时至少该进入「可能结束」，实际 ${atFloor.decision}",
            atFloor.decision == TurnDecision.POSSIBLE_END || atFloor.decision == TurnDecision.END,
        )
    }

    // -----------------------------------------------------------------------
    // 刻意偏离：提前到 baseSilenceTimeoutMs
    // -----------------------------------------------------------------------

    @Test
    fun `允许结束的时间被刻意提前，但仍在合理区间里`() {
        // 规范要等到 1500ms 才「进一步判断」，实现提前到了 baseSilenceTimeoutMs。
        // 这条用例**不是**要求实现等于规范，而是把偏离的**幅度**钉住：
        // ```text
        // 下界 700ms   规范的硬下限（上面那条用例扫的就是它）
        // 上界 1500ms  规范原本要等到的地方 —— 比它更慢就失去了「提前」的意义
        // ```
        // 调出这个区间时，这条会红，逼人回来解释「这次偏离是为了什么」。
        val config = TurnConfig()

        assertTrue(
            "baseSilenceTimeoutMs=${config.baseSilenceTimeoutMs} 超出了 700..1500 —— " +
                "低于 700 会破坏 §21 要求 6，高于 1500 就没有「提前」可言了",
            config.baseSilenceTimeoutMs in HARD_FLOOR_MS..SPEC_JUDGE_AT_MS,
        )
    }

    private companion object {
        /** 规范 §21 / §102 要求 6 的硬下限。 */
        const val HARD_FLOOR_MS = 700L

        /** 规范 §21 原本要等到这里才「进一步判断」。 */
        const val SPEC_JUDGE_AT_MS = 1_500L
    }
}
