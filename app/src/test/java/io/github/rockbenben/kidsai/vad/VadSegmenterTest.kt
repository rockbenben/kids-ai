package io.github.rockbenben.kidsai.vad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VAD 滞回分段。
 *
 * 这是 Phase 2 里最容易被写错、也最容易在真机上表现为「AI 莫名其妙抢话」的一块：
 * - 孩子说话中间每个音节之间的空隙不能被判成「这段人声结束」；
 * - 咳嗽、碰桌子这种瞬时爆音不能被判成「开始说话」。
 *
 * 用 frameSamples=512 @16kHz → 每帧 32ms，
 * minSpeechMs=96（3 帧）、minSilenceMs=160（5 帧），方便按帧数推算。
 */
class VadSegmenterTest {

    private val config = VadConfig(
        sampleRateHz = 16_000,
        frameSamples = 512,
        minSpeechMs = 96,
        minSilenceMs = 160,
    )

    private val frameMs = config.frameMs // 32

    private fun speech(confidence: Float = 0.95f) = VadResult(speech = true, confidence = confidence)

    private fun silence(confidence: Float = 0.01f) = VadResult(speech = false, confidence = confidence)

    private fun VadSegmenter.feed(vararg results: VadResult): List<VadEvent> =
        results.map { accept(it, frameMs) }

    @Test
    fun `帧长换算符合预期`() {
        assertEquals(32L, frameMs)
    }

    @Test
    fun `人声不足 minSpeechMs 不会开始语音段`() {
        val segmenter = VadSegmenter(config)

        val events = segmenter.feed(speech(), speech())

        assertTrue(events.all { it == VadEvent.None })
        assertFalse(segmenter.isSpeaking)
    }

    @Test
    fun `连续人声达到 minSpeechMs 时开始语音段`() {
        val segmenter = VadSegmenter(config)

        val events = segmenter.feed(speech(), speech(), speech())

        assertTrue(events[0] == VadEvent.None)
        assertTrue(events[1] == VadEvent.None)
        assertTrue("第三帧应触发开始", events[2] is VadEvent.SpeechStarted)
        assertTrue(segmenter.isSpeaking)
        assertEquals(0.95f, (events[2] as VadEvent.SpeechStarted).confidence, 0.0001f)
    }

    @Test
    fun `瞬时爆音不会被判成开始说话`() {
        val segmenter = VadSegmenter(config)

        // 咳嗽：一帧有能量，然后立刻安静
        val events = segmenter.feed(speech(0.99f), silence(), silence(), silence(), silence())

        assertTrue("不应触发 SpeechStarted", events.none { it is VadEvent.SpeechStarted })
        assertFalse(segmenter.isSpeaking)
    }

    @Test
    fun `语音段内音节之间的短暂静音不会结束语音段`() {
        val segmenter = VadSegmenter(config)

        segmenter.feed(speech(), speech(), speech())
        assertTrue(segmenter.isSpeaking)

        // 一个音节间隙：1 帧静音，远小于 minSilenceMs
        val events = segmenter.feed(silence())

        assertTrue(events.none { it is VadEvent.SpeechEnded })
        assertTrue("仍应处于语音段内", segmenter.isSpeaking)
        assertEquals(frameMs, segmenter.currentSilenceMs)
    }

    @Test
    fun `静音达到 minSilenceMs 才结束语音段`() {
        val segmenter = VadSegmenter(config)

        segmenter.feed(speech(), speech(), speech(), speech()) // 4 帧人声 = 128ms
        assertTrue(segmenter.isSpeaking)

        val events = segmenter.feed(
            silence(), silence(), silence(), silence(), silence(),
        )

        // 前 4 帧静音还不够（128 < 160），第 5 帧才结束
        assertTrue(events.take(4).all { it == VadEvent.None })
        val ended = events[4]
        assertTrue("第五帧应结束语音段", ended is VadEvent.SpeechEnded)
        // 纯人声时长 = 4 帧 × 32ms
        assertEquals(128L, (ended as VadEvent.SpeechEnded).speechDurationMs)
        assertFalse(segmenter.isSpeaking)
    }

    @Test
    fun `一段完整的说话到静音过程`() {
        val segmenter = VadSegmenter(config)
        val collected = mutableListOf<VadEvent>()

        repeat(10) { collected += segmenter.accept(speech(), frameMs) }
        repeat(6) { collected += segmenter.accept(silence(), frameMs) }

        val started = collected.filterIsInstance<VadEvent.SpeechStarted>()
        val ended = collected.filterIsInstance<VadEvent.SpeechEnded>()

        assertEquals(1, started.size)
        assertEquals(1, ended.size)
        assertEquals(10 * 32L, ended[0].speechDurationMs)
    }

    @Test
    fun `置信度低于阈值不算人声`() {
        val segmenter = VadSegmenter(config)

        // speech=true 但置信度只有 0.3，低于 0.5
        val events = segmenter.feed(
            VadResult(speech = true, confidence = 0.3f),
            VadResult(speech = true, confidence = 0.3f),
            VadResult(speech = true, confidence = 0.3f),
        )

        assertTrue(events.none { it is VadEvent.SpeechStarted })
        assertFalse(segmenter.isSpeaking)
    }

    @Test
    fun `AI 说话时会提高阈值避免自己触发自己`() {
        val aiSpeakingConfig = config.copy(aiSpeakingSensitivityScale = 1.6f)
        val threshold = aiSpeakingConfig.effectiveThreshold(aiSpeaking = true)
        assertEquals(0.8f, threshold, 0.0001f)

        val segmenter = VadSegmenter(aiSpeakingConfig)
        val midConfidence = VadResult(speech = true, confidence = 0.6f)

        // 正常情况下 0.6 算人声
        segmenter.feed(midConfidence, midConfidence, midConfidence)
        assertTrue(segmenter.isSpeaking)

        // 但 AI 正在播放时，0.6 < 0.8，不算
        val aiSegmenter = VadSegmenter(aiSpeakingConfig)
        aiSegmenter.aiSpeaking = true
        aiSegmenter.feed(midConfidence, midConfidence, midConfidence)
        assertFalse("AI 播放期间不应被自己触发", aiSegmenter.isSpeaking)
    }

    @Test
    fun `阈值会被夹在 0_95 以内`() {
        val extreme = config.copy(speechThreshold = 0.9f, aiSpeakingSensitivityScale = 5f)
        assertEquals(0.95f, extreme.effectiveThreshold(aiSpeaking = true), 0.0001f)
    }

    @Test
    fun `reset 会回到初始状态`() {
        val segmenter = VadSegmenter(config)
        segmenter.feed(speech(), speech(), speech())
        assertTrue(segmenter.isSpeaking)

        segmenter.reset()

        assertFalse(segmenter.isSpeaking)
        assertEquals(0L, segmenter.currentSpeechDurationMs)
        assertEquals(0L, segmenter.currentSilenceMs)
    }

    @Test
    fun `连续两段人声会分别上报`() {
        val segmenter = VadSegmenter(config)
        val collected = mutableListOf<VadEvent>()

        repeat(4) { collected += segmenter.accept(speech(), frameMs) }
        repeat(6) { collected += segmenter.accept(silence(), frameMs) }
        repeat(4) { collected += segmenter.accept(speech(), frameMs) }
        repeat(6) { collected += segmenter.accept(silence(), frameMs) }

        assertEquals(2, collected.filterIsInstance<VadEvent.SpeechStarted>().size)
        assertEquals(2, collected.filterIsInstance<VadEvent.SpeechEnded>().size)
    }

    // -----------------------------------------------------------------------
    // AI 说话时的「打断确认窗口」
    //
    // 真机反馈（2026-09-18）：本地识别下，**不是人声的响动也会把 AI 打断**
    // （咳嗽、关门、电视，甚至 AI 自己从扬声器漏回来的声音）——
    // 「体验其实蛮差的」。
    //
    // 原因：判「开始说话」的门槛只有 minSpeechMs（100ms），而且**不论 AI
    // 在不在说话都一样**。100ms 对「起一轮」够用，对「打断」远远不够。
    // -----------------------------------------------------------------------

    @Test
    fun `AI 说话时，短促响动不再把 AI 打断`() {
        val segmenter = VadSegmenter(config)
        segmenter.aiSpeaking = true

        // 4 帧 = 128ms。平时（minSpeechMs=96）早就判开始了 ——
        // 而这正是「咳嗽一下 AI 就闭嘴」的长度。
        val events = segmenter.feed(speech(0.99f), speech(0.99f), speech(0.99f), speech(0.99f))

        assertTrue(
            "AI 说话时 128ms 不该判成打断，实际 $events",
            events.none { it is VadEvent.SpeechStarted },
        )
        assertFalse(segmenter.isSpeaking)
    }

    @Test
    fun `AI 说话时，孩子真的开口仍然打得断`() {
        // 反向：窗口不能长到「孩子喊了半天 AI 还在说」。
        //
        // ⚠️ 帧数**从配置算**，不要写死 —— 门槛从 200 提到 500 时，
        // 写死 7 帧的那一版就红了，而它红的理由是「门槛变了」，
        // 不是「打断坏了」。这类断言要跟着配置走。
        val segmenter = VadSegmenter(config)
        segmenter.aiSpeaking = true

        val framesNeeded = (config.aiSpeakingMinSpeechMs / frameMs).toInt() + 1
        val events = segmenter.feed(*Array(framesNeeded) { speech() })
        val pushedMs = framesNeeded * frameMs

        assertTrue(
            "孩子真的说话必须能打断（推了 $framesNeeded 帧 = $pushedMs" +
                "ms，门槛 ${config.aiSpeakingMinSpeechMs}ms），实际 $events",
            events.last() is VadEvent.SpeechStarted,
        )
        assertTrue(segmenter.isSpeaking)
    }

    @Test
    fun `AI 不说话时门槛不变 —— 别把「起一轮」也一起变钝`() {
        // 这条防的是「顺手把 minSpeechMs 也调大」：那会让**每一轮**都慢半拍，
        // 而 AI 不说话时误判的代价很小（多起一轮，识别出空白文本）。
        val segmenter = VadSegmenter(config)

        val events = segmenter.feed(speech(), speech(), speech())

        assertTrue("3 帧（96ms）就该开始", events[2] is VadEvent.SpeechStarted)
    }

    @Test
    fun `SpeechStarted 带上已累积的人声时长 —— 打断延迟要靠它回推`() {
        // 有了确认窗口之后，「收到事件那一刻」不再等于「孩子开口那一刻」。
        // 指标必须能从事件里回推出后者，否则窗口越长、指标越假。
        val segmenter = VadSegmenter(config)

        val events = segmenter.feed(speech(), speech(), speech())

        val started = events[2] as VadEvent.SpeechStarted
        assertEquals("3 帧 × 32ms", 96L, started.speechDurationMs)
    }

    @Test
    fun `AI 说话时的门槛不能配得比平时松`() {
        // 配反了等于「AI 一开口就更容易被打断」，与这个参数的用途正好相反。
        // 让它在构造时就炸，而不是等真机上表现诡异。
        val failure = runCatching {
            VadConfig(minSpeechMs = 300, aiSpeakingMinSpeechMs = 200)
        }.exceptionOrNull()

        assertTrue(
            "minSpeechMs > aiSpeakingMinSpeechMs 时应当直接拒绝构造，实际 $failure",
            failure is IllegalArgumentException,
        )
    }
}
