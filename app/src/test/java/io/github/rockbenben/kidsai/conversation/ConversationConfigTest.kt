package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.audio.AudioRecordRecorder
import io.github.rockbenben.kidsai.vad.VadConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话时序配置（方案 §21 / §57 / §89 / §90）。
 *
 * 这个类的存在理由很窄但很硬：**它里面的校验守着几条跨包的隐含关系**，
 * 而那些关系一旦断掉，症状不是报错，而是某一条分支**静默地永远不生效**。
 *
 * ```text
 * turn.shortSilenceMs      > vad.minSilenceMs          「换气窗口」那一支
 * bargeInUnknownSpeechMs   > vad.aiSpeakingMinSpeechMs 伪双工的内容判定
 * ```
 *
 * 两组值分别住在 `turn` / `conversation` 与 `vad` 两个包里，
 * 各自的单元测试都看不到对方 —— 所以关系本身必须有测试。
 */
class ConversationConfigTest {

    private val config = ConversationConfig()

    @Test
    fun `默认时序符合当前取舍`() {
        assertEquals(400L, config.preRollMs)
        assertEquals(1_200L, config.interruptBudgetMs)
        assertEquals(1_000L, config.bargeInUnknownSpeechMs)
    }

    @Test
    fun `伪双工的兜底阈值必须大于打断门槛`() {
        // ## 这条守的是「伪双工有没有真的生效」
        //
        // 伪双工的流程是：VAD 说孩子开口（门槛 500ms）→ **先不停** →
        // ASR 给出文本 → 按内容判。而兜底是「人声够长却什么都没识别出来 → 照样停」。
        //
        // 兜底阈值一旦小于等于门槛，**每一段人声在 VAD 判定的那一刻就已经满足兜底**，
        // 内容判定永远轮不到 —— 又回到「够长就掐断」的老行为。
        // 而它不会报错、也不会让任何测试变红（那只是「判得早了一点」）。
        assertThrows(IllegalArgumentException::class.java) {
            ConversationConfig(
                vad = VadConfig(aiSpeakingMinSpeechMs = 500),
                bargeInUnknownSpeechMs = 500,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConversationConfig(
                vad = VadConfig(aiSpeakingMinSpeechMs = 500),
                bargeInUnknownSpeechMs = 300,
            )
        }
    }

    @Test
    fun `默认配置满足那条校验`() {
        // 反面：默认值必须能构造出来（否则整个 App 起不来）。
        // 与上面那条配对 —— 只测「非法会被拒」的话，把默认值调成非法也能过。
        assertTrue(
            "默认的兜底阈值 ${config.bargeInUnknownSpeechMs}ms 必须大于 " +
                "AI 说话时的打断门槛 ${config.vad.aiSpeakingMinSpeechMs}ms",
            config.bargeInUnknownSpeechMs > config.vad.aiSpeakingMinSpeechMs,
        )
    }

    @Test
    fun `换气窗口必须大于 VAD 的滞回窗口`() {
        // 回合判定只在 VAD 判出 SpeechEnded 之后才开始跑，所以第一次拿到
        // 静音时长时它已经 ≈ minSilenceMs 了 —— 短静音阈值比它小的话，
        // 那一支永远不会生效（2026-09-18 就是这么踩的）。
        assertThrows(IllegalArgumentException::class.java) {
            ConversationConfig(
                vad = VadConfig(minSilenceMs = 700),
                turn = io.github.rockbenben.kidsai.turn.TurnConfig(shortSilenceMs = 300),
            )
        }
    }

    @Test
    fun `打断预算必须给确认窗口留出明显余量`() {
        // 预算比窗口还小的话，每次测量都贴着上限 —— 那条断言就变成了随机失败源。
        // 伪双工之后预算里还要装一次「等 ASR 文本」，所以余量要求更大。
        val window = config.vad.aiSpeakingMinSpeechMs
        assertTrue(
            "预算 ${config.interruptBudgetMs}ms 相对确认窗口 ${window}ms 余量太小",
            config.interruptBudgetMs >= window * 2,
        )
    }

    // -----------------------------------------------------------------------
    // 规范给的是**区间**的那几条
    //
    // 为什么单独一组：规范写「300~500ms」这种区间时，它约束的**不是某一个值**，
    // 而是「不许出这个区间」—— 而这句话没有任何东西守着。
    // 调出区间的代价都是实在的（写在各自字段的注释里），但调出去之后
    // 不会有任何测试变红，只会「感觉不太对」。
    // -----------------------------------------------------------------------

    @Test
    fun `方案 89 与 102 要求 7 —— pre-roll 必须落在 300~500ms`() {
        // 太短：孩子开口的第一个字被吃掉（那正是 §102 要求 6 要防的）。
        // 太长：每次多带一段「开口之前」的声音发给 ASR，云端那条路上直接进往返。
        assertTrue(
            "preRollMs=${config.preRollMs} 超出规范 §89 / §102 要求 7 的 300~500ms —— " +
                "调小会吃掉孩子开头的字，调大会每次都多一段无用的音频进 ASR 往返",
            config.preRollMs in 300L..500L,
        )
    }

    @Test
    fun `方案 13 —— 音频块时长必须落在 20~40ms`() {
        // ⚠️ 这条**不在配置上**了：`ConversationConfig.audioChunkMs` 已经删掉。
        //
        // 它是一个「看起来像流水线参数、其实只影响显示」的字段 —— 真正的块长在
        // `AudioRecordRecorder` 的构造参数里，而引擎的丢块横幅又自己写了一份。
        // 三份表述，谁都不从谁那儿推。现在唯一的来源是
        // `AudioRecorder.chunkDurationMs`。
        //
        // 所以这条断言改成钉**那个真正的来源**。
        assertTrue(
            "采集器的默认块长 ${AudioRecordRecorder.DEFAULT_CHUNK_MS}ms 超出规范 §13 的 20~40ms —— " +
                "块越长，VAD 判定与打断停止的粒度就越粗，每一跳都多那么多延迟",
            AudioRecordRecorder.DEFAULT_CHUNK_MS in 20..40,
        )
    }

    @Test
    fun `方案 32 —— 上下文只带最近 10~20 轮`() {
        // 规范的原话是「不要无限发送聊天历史」—— 既贵又慢，对儿童场景没有收益。
        // 上限 20 是规范给的边界，再往上就该先问「凭什么」。
        assertTrue(
            "maxRecentMessages=${config.chat.maxRecentMessages} 超出规范 §32 的 10~20",
            config.chat.maxRecentMessages in 10..20,
        )
    }
}
