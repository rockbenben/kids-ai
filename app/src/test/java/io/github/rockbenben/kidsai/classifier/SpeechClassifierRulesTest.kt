package io.github.rockbenben.kidsai.classifier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「拿到分类结果之后该怎么处理」这半边的规则。
 *
 * ## 为什么这组单独存在，而不是塞进 [RuleBasedSpeechClassifierTest]
 *
 * 那边测的是「分类器判得对不对」（规则、词表、阈值）；
 * 这边测的是**产品决策** —— 「咳嗽要不要让 AI 说话」。
 *
 * 两件事的稳定性完全不同：阈值会随真机反馈调，而产品决策不该跟着动。
 * 所以分开放，改阈值时这一组**一条都不该变**。
 *
 * ## 2026-09-18：判据从白名单改成了黑名单
 *
 * 原来是「只有 `CHILD_SPEECH` 可以触发回复」，注释里留着一句警告：
 * 「第一版的分类器没有模型，拿不准时会返回 `UNKNOWN`，
 * 直接接起来的结果是**孩子说话，AI 永远不回复**」。
 *
 * 接的时候按那句警告做了显式决定：**`UNKNOWN` 放行**。
 * 判据是方案 §2.1 那条不对称的取舍 —— 把孩子的说话误判成噪音
 * （AI 一声不响）比多回一句糟得多。所以只有**明确认出不是说话**的才拦。
 */
class SpeechClassifierRulesTest {

    private fun result(speechClass: SpeechClass) =
        ClassificationResult(speechClass = speechClass, confidence = 0.9f, reason = "test")

    @Test
    fun `咳嗽、噪声、笑声、音乐、电视一律不触发回复`() {
        // 方案 §62 的硬要求。这一条是分类器接上之后真正生效的部分 ——
        // 在此之前，孩子咳嗽一声，AI 会认真地回一句「嗯，我在听呀」。
        for (blocked in listOf(
            SpeechClass.NOISE,
            SpeechClass.COUGH,
            SpeechClass.LAUGHTER,
            SpeechClass.MUSIC,
            SpeechClass.TV,
        )) {
            assertFalse("$blocked 不该触发回复", result(blocked).canTriggerResponse)
        }
    }

    @Test
    fun `孩子说话当然要触发回复`() {
        assertTrue(result(SpeechClass.CHILD_SPEECH).canTriggerResponse)
    }

    @Test
    fun `拿不准时必须放行 —— 这是接分类器之前必须先解决的那个坑`() {
        // 这条把 ClassificationResult 注释里说的那个坑钉成了可执行的断言。
        //
        // 规则版分类器**没有模型**，拿不准时最自然的返回值就是 UNKNOWN。
        // 而「拿不准」有两种成因，代价完全不对称：
        //   其实是孩子在说话 → 拦掉 = AI 不理他（孩子对着哑巴说话）
        //   其实真是噪音     → 放行 = 多回一句（顶多答非所问）
        // 所以 UNKNOWN 必须放行。
        assertTrue(
            "拿不准就当作是孩子在说 —— 拦掉的代价大得多（方案 §2.1）",
            result(SpeechClass.UNKNOWN).canTriggerResponse,
        )
    }

    @Test
    fun `笑声拦掉是刻意的 —— 方案 §62 不许它直接调用 LLM`() {
        // 规范把输入输出写得很死：
        //   输入：笑声      预期：NOISE / BACKCHANNEL      不能直接：调用 LLM
        //
        // 也就是说笑声该走一条**固定的短反馈**，而不是让模型自由发挥。
        // 而 backchannel 那一档还没做，所以现在先拦掉 ——
        // 放行的话孩子笑一声会换来一段最多 80 字的正经回复，那是 §62 不许的。
        //
        // 将来 backchannel 落地时这条会红，那正是它该做的事：
        // 逼改动者把「允许回复」改成「允许回复但限制在固定短反馈里」，
        // 而不是简单地把它从黑名单里拿掉。
        assertFalse(result(SpeechClass.LAUGHTER).canTriggerResponse)
    }

    @Test
    fun `大人说话放行 —— 规则版分不出大人和孩子，判错的代价落在孩子身上`() {
        // 规则版永远返回不了 ADULT_SPEECH（文本上看不出是谁在说）。
        // 但万一将来某个实现判错了，把**孩子**判成大人，
        // 那 AI 就不理他了 —— 而那是这个产品最不能出的事。
        assertTrue(result(SpeechClass.ADULT_SPEECH).canTriggerResponse)
    }

    @Test
    fun `能触发回复的正好是「孩子、大人、拿不准」三类 —— 新增类型时这条会拦住顺手放行`() {
        // 对**全部枚举值**取集合相等，所以：
        // 将来有人加一个 SpeechClass，它会默认落在「放行」那一侧（黑名单的语义），
        // 于是这条断言会红 —— 逼他想清楚「这一类到底该不该让 AI 开口」，
        // 而不是新增一个类型就悄悄改变了行为。
        //
        // （第一版写成 `decided.size == SpeechClass.entries.size` —— 那是**恒真**的，
        // 永远不会失败。同一个「空断言」的坑这个项目里踩过不止一次。）
        val canTrigger = SpeechClass.entries
            .filter { result(it).canTriggerResponse }
            .toSet()

        assertEquals(
            "方案 §62：咳嗽、噪声、笑声、音乐、电视都不能触发回复",
            setOf(
                SpeechClass.CHILD_SPEECH,
                SpeechClass.ADULT_SPEECH,
                SpeechClass.UNKNOWN,
            ),
            canTrigger,
        )
    }

    @Test
    fun `咳嗽与噪声一律不送转写`() {
        // 不送转写是省钱也是省时间；更重要的是**不让它们进入后面的判定链路**。
        assertFalse(result(SpeechClass.COUGH).shouldTranscribe)
        assertFalse(result(SpeechClass.NOISE).shouldTranscribe)
        assertFalse(result(SpeechClass.MUSIC).shouldTranscribe)
        assertFalse(result(SpeechClass.TV).shouldTranscribe)
    }

    @Test
    fun `孩子与大人说话都要送转写 —— 大人说话也该被识别出来`() {
        assertTrue(result(SpeechClass.CHILD_SPEECH).shouldTranscribe)
        assertTrue(result(SpeechClass.ADULT_SPEECH).shouldTranscribe)
    }

    @Test
    fun `UNKNOWN 也要送转写 —— 两个方向的判据刻意相反`() {
        // `shouldTranscribe` 是**白名单**（多送一次只花点时间，
        // 少送一次就是漏掉孩子说的话），
        // `canTriggerResponse` 是**黑名单**（多回一句无所谓，
        // 少回一次就是不理孩子）。
        //
        // 两个方向的代价不对称，所以判据也刻意相反 —— 一起写在这里，
        // 免得将来有人「统一一下风格」把它们改成同一种。
        assertTrue(result(SpeechClass.UNKNOWN).shouldTranscribe)
    }
}
