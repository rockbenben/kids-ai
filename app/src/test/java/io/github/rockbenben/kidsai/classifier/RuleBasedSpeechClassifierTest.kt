package io.github.rockbenben.kidsai.classifier

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则版声音分类器（方案 §16）。
 *
 * ## 这组测的是「判得对不对」，不是「判完怎么处理」
 *
 * 后者在 [SpeechClassifierRulesTest] 里 —— 那边是产品决策，不该跟着阈值一起动。
 *
 * ## 为什么不用真实音频
 *
 * 规则版**只看文本、置信度和时长**（方案 §16 说第一版不要用模型）。
 * 所以这组不需要音频样本，也就不需要把一段 WAV 打进测试资源 ——
 * 那些样本能测的是模型版，不是这一版。
 */
class RuleBasedSpeechClassifierTest {

    private val classifier = RuleBasedSpeechClassifier()

    private fun classify(
        transcript: String?,
        confidence: Float? = null,
        durationMs: Long = 2_000,
    ): ClassificationResult = runBlocking {
        classifier.classify(transcript, confidence, durationMs)
    }

    // -----------------------------------------------------------------------
    // 有文本：正常说话
    // -----------------------------------------------------------------------

    @Test
    fun `一句正常的童言被判成孩子在说话`() {
        val result = classify("爸爸今天给我买了一个奥特曼")

        assertEquals(SpeechClass.CHILD_SPEECH, result.speechClass)
        assertTrue("孩子在说话就必须放行", result.canTriggerResponse)
    }

    @Test
    fun `短句也是说话 —— 只要识别出了文本`() {
        // 「好」「不要」这种一个词的回应照样该让 AI 说话。
        // 只有**没有文本**时才用「短促」去推断噪音，见下面的用例。
        assertEquals(SpeechClass.CHILD_SPEECH, classify("好", durationMs = 400).speechClass)
        assertEquals(SpeechClass.CHILD_SPEECH, classify("不要", durationMs = 500).speechClass)
    }

    @Test
    fun `提到咳嗽的整句话不能被当成咳嗽`() {
        // 这是这一组最重要的一条负例。
        //
        // 匹配的是**归一化后的整串相等**，不是 contains —— 否则
        // 「我咳嗽了」「奶奶咳嗽了，我给她倒水」都会被拦掉，
        // 而那是孩子在认真地说话。
        assertEquals(SpeechClass.CHILD_SPEECH, classify("我咳嗽了").speechClass)
        assertEquals(SpeechClass.CHILD_SPEECH, classify("奶奶咳嗽了，我给她倒水").speechClass)
        assertEquals(SpeechClass.CHILD_SPEECH, classify("我在学咳嗽").speechClass)
    }

    @Test
    fun `带笑的词也不能被当成笑声`() {
        assertEquals(SpeechClass.CHILD_SPEECH, classify("哈哈镜是什么").speechClass)
        assertEquals(SpeechClass.CHILD_SPEECH, classify("我在大笑").speechClass)
    }

    // -----------------------------------------------------------------------
    // 有文本：拟声词
    // -----------------------------------------------------------------------

    @Test
    fun `咳嗽的拟声词被判成咳嗽`() {
        for (text in listOf("咳", "咳咳", "咳咳咳", "喀喀")) {
            assertEquals("「$text」应当被判成咳嗽", SpeechClass.COUGH, classify(text).speechClass)
        }
    }

    @Test
    fun `咳嗽被 ASR 切成几段时也要认出来`() {
        // ASR 经常把一次咳嗽切成「咳。咳。」或「咳 咳」——
        // 不归一化的话它们会落到「有文本 → 孩子在说话」，
        // 于是 AI 对着两声咳嗽认真地回一句话。
        for (text in listOf("咳、咳", "咳。咳。", "咳 咳", "咳，咳！")) {
            assertEquals("「$text」应当被判成咳嗽", SpeechClass.COUGH, classify(text).speechClass)
        }
    }

    @Test
    fun `笑声的拟声词被判成笑声`() {
        for (text in listOf("哈哈", "哈哈哈", "呵呵", "嘿嘿嘿", "嘻嘻", "扑哧")) {
            assertEquals("「$text」应当被判成笑声", SpeechClass.LAUGHTER, classify(text).speechClass)
        }
    }

    @Test
    fun `重复字符的拟声也要认出来 —— 不只是词表里那几个`() {
        // 「哈哈哈哈哈」这种任意长度的重复，词表列不完，靠规则认。
        assertEquals(SpeechClass.LAUGHTER, classify("哈哈哈哈哈哈哈哈哈").speechClass)
        assertEquals(SpeechClass.LAUGHTER, classify("呵呵呵呵").speechClass)
        assertEquals(SpeechClass.COUGH, classify("咳咳咳咳咳咳").speechClass)
    }

    @Test
    fun `单个「哈」算笑声，单个「咳」算咳嗽`() {
        // ASR 对一声短促的咳/笑经常只给一个字。
        // 一个字不足以构成一句话，所以按拟声处理是安全的。
        assertEquals(SpeechClass.LAUGHTER, classify("哈").speechClass)
        assertEquals(SpeechClass.COUGH, classify("咳").speechClass)
    }

    @Test
    fun `咳嗽与笑声都不放行回复`() {
        assertFalse(classify("咳咳").canTriggerResponse)
        assertFalse(classify("哈哈哈").canTriggerResponse)
    }

    // -----------------------------------------------------------------------
    // 没有文本：靠时长与置信度推断
    // -----------------------------------------------------------------------

    @Test
    fun `没有文本而且很短 → 噪音`() {
        // 方案 §16 的原话：「没有 ASR 文本 + 短促声音 + 低 confidence = noise」。
        val result = classify(transcript = null, durationMs = 300)

        assertEquals(SpeechClass.NOISE, result.speechClass)
        assertFalse("噪音不该让 AI 开口", result.canTriggerResponse)
    }

    @Test
    fun `空字符串与纯空白也算没有文本`() {
        assertEquals(SpeechClass.NOISE, classify("", durationMs = 300).speechClass)
        assertEquals(SpeechClass.NOISE, classify("   ", durationMs = 300).speechClass)
    }

    @Test
    fun `没有文本但说得挺久 → 拿不准，而不是噪音`() {
        // 孩子说了话却没被识别出来，是「识别不出来」而不是「噪音」——
        // 两者的差别很要紧：后者不需要报警，前者需要（见引擎里的
        // noRecognitionMessage）。所以这里必须给 UNKNOWN。
        val result = classify(transcript = null, durationMs = 2_000)

        assertEquals(SpeechClass.UNKNOWN, result.speechClass)
        assertTrue("拿不准必须放行（见 ClassificationResult 的注释）", result.canTriggerResponse)
    }

    @Test
    fun `没有文本 + 置信度明确很低 → 噪音`() {
        val result = classify(transcript = null, confidence = 0.1f, durationMs = 2_000)

        assertEquals(SpeechClass.NOISE, result.speechClass)
    }

    @Test
    fun `置信度为 null 不能当成「很低」`() {
        // null 的含义是**这家不返回置信度**（OpenAI 兼容的转写接口就是这样），
        // 也就是「不知道」。把「不知道」当成「很低」的后果是：
        // 所有云端识别的结果都被判成噪音，孩子说什么 AI 都不理。
        val result = classify(transcript = null, confidence = null, durationMs = 2_000)

        assertEquals(SpeechClass.UNKNOWN, result.speechClass)
    }

    @Test
    fun `置信度不算低时也不判成噪音`() {
        assertEquals(
            SpeechClass.UNKNOWN,
            classify(transcript = null, confidence = 0.9f, durationMs = 2_000).speechClass,
        )
    }

    // -----------------------------------------------------------------------
    // 阈值边界
    // -----------------------------------------------------------------------

    @Test
    fun `时长的边界是「短于阈值」而不是「不长于」`() {
        val c = RuleBasedSpeechClassifier(shortUtteranceMs = 600)

        assertEquals(
            SpeechClass.NOISE,
            runBlocking { c.classify(null, null, 599) }.speechClass,
        )
        assertEquals(
            "正好等于阈值时不该判成噪音",
            SpeechClass.UNKNOWN,
            runBlocking { c.classify(null, null, 600) }.speechClass,
        )
    }

    @Test
    fun `时长为 0 时不判成噪音`() {
        // 0 表示「引擎还没记到时长」（VAD 没报过 SpeechEnded），
        // 那是**不知道**，不是「很短」。判成噪音会让这一轮静默消失。
        assertEquals(SpeechClass.UNKNOWN, classify(transcript = null, durationMs = 0).speechClass)
    }

    @Test
    fun `阈值可以调，而且真的生效`() {
        // 调参能力必须有测试 —— 否则「构造参数加了但没人读」是这类代码的常见形态。
        val strict = RuleBasedSpeechClassifier(shortUtteranceMs = 1_500)

        assertEquals(
            "1500ms 以下都算短促",
            SpeechClass.NOISE,
            runBlocking { strict.classify(null, null, 1_000) }.speechClass,
        )
    }

    @Test
    fun `置信度阈值可以调，而且真的生效`() {
        val strict = RuleBasedSpeechClassifier(lowConfidenceThreshold = 0.9f)

        assertEquals(
            SpeechClass.NOISE,
            runBlocking { strict.classify(null, 0.5f, 2_000) }.speechClass,
        )
    }

    // -----------------------------------------------------------------------
    // reason：调试面板靠它解释「为什么没理我」
    // -----------------------------------------------------------------------

    @Test
    fun `每一种结果都给出非空的依据`() {
        val results = listOf(
            classify("你好呀"),
            classify("咳咳"),
            classify("哈哈"),
            classify(null, durationMs = 300),
            classify(null, confidence = 0.1f, durationMs = 2_000),
            classify(null, durationMs = 2_000),
        )

        for (result in results) {
            assertTrue(
                "${result.speechClass} 没有给出依据，调试面板上就只能看到结果、看不到原因",
                result.reason.isNotBlank(),
            )
        }
    }

    @Test
    fun `依据里不能带原文，只能给长度`() {
        // ## ⚠️ 这条断言 2026-09-19 **反过来了**
        //
        // 它原来叫「依据里带上原文，但不能无限长」，断言的是
        // `reason.contains(long.take(10))` —— 理由是「调试面板上要能对照」。
        //
        // 而这条依据经 `ConversationDebugState.speechClassReason` 一路走到
        // 调试面板底部的**「复制诊断信息」**，而那份报告是要**贴出去**的
        // （离开这台设备、贴进聊天窗口）。于是孩子说的前 20 个字跟着走了。
        // 方案 §7 / §56 写得很清楚：报告里只给长度、不给内容。
        //
        // 「想对照着看」并不缺 —— 面板上的 `partial` / `final` 两行本来就
        // 显示原文（本机、临时、只在眼前，那是刻意的）。缺的只是别把它复制走。
        //
        // 同一件事在**报告那一层**由 `DiagnosticsPrivacyTest` 守着；
        // 这一条是它在**生产者这一层**的守卫 —— 两层都要，因为
        // 「报告只拼字段」而「字段由生产者填」。
        val long = "这是一句很长很长很长很长很长很长很长很长很长的话"
        val reason = classify(long).reason

        long.windowed(4).forEach { gram ->
            assertFalse("依据里出现了原文的片段「$gram」，实际：$reason", reason.contains(gram))
        }
        assertTrue(
            "要给长度 —— 那是替代原文的信息，缺了排查就瞎了，实际：$reason",
            reason.contains("${long.length} 字"),
        )
    }

    @Test
    fun `置信度都在合理区间里`() {
        val results = listOf(
            classify("你好呀"),
            classify("咳咳"),
            classify(null, durationMs = 300),
            classify(null, durationMs = 2_000),
        )

        for (result in results) {
            assertTrue(
                "${result.speechClass} 的置信度 ${result.confidence} 不在 0..1",
                result.confidence in 0f..1f,
            )
        }
    }
}
