package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.testutil.FakeAudioPlayer
import io.github.rockbenben.kidsai.testutil.FakeTtsProvider
import io.github.rockbenben.kidsai.testutil.awaitUntil
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TTS 引擎（方案 §33 / §57 / §67 / §100）。
 *
 * 三件最要紧的事：
 * 1. **不阻塞调用方**（§100 要求 7）—— 否则孩子在 AI 说话期间插话就没人处理；
 * 2. **失败要能降级**（§67）—— 远端挂了用本地，本地也不行就安静回监听；
 * 3. **stop 要立即生效**（§63）—— 孩子一句「不是！」，AI 必须马上闭嘴。
 */
class DefaultTtsEngineTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun engine(
        providers: List<TtsProvider>,
        player: FakeAudioPlayer = FakeAudioPlayer(),
        config: TtsConfig = TtsConfig(),
    ) = DefaultTtsEngine(
        providers = providers,
        audioPlayer = player,
        scope = scope,
        format = AudioFormat.PCM_16K_MONO,
        config = config,
    )

    /**
     * 说**完整的一轮**。
     *
     * 引擎的契约是「一轮 = [TtsEngine.speak] + 若干 [TtsEngine.append] +
     * [TtsEngine.endSpeech]」。不调 `endSpeech` 的话这一轮不会结束 ——
     * 要等兜底超时才收（那是给「调用方漏了一步」准备的，不是正常路径）。
     *
     * 这个文件里绝大多数用例测的就是「一轮完整的话」，所以包一层。
     * 专门测「分多次交进来」的那几条用的是裸 `speak` / `append`。
     */
    private fun DefaultTtsEngine.say(text: String) {
        speak(text)
        endSpeech()
    }

    // -----------------------------------------------------------------------
    // 正常播放
    // -----------------------------------------------------------------------

    @Test
    fun `speak 会把音频写进播放器`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = listOf(ByteArray(640), ByteArray(640)))
        val tts = engine(listOf(provider), player)

        tts.say("你好呀")

        awaitUntil { player.finishCount == 1 }
        assertEquals(2, player.written.size)
        assertEquals(1280, player.totalBytesWritten)
        assertEquals(listOf("你好呀"), provider.synthesizedTexts)
    }

    @Test
    fun `播放会依次发出 Started 与 Finished 事件`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider()
        val tts = engine(listOf(provider), player)

        val events = CopyOnWriteArrayList<TtsPlaybackEvent>()
        scope.launch { tts.playbackEvents().collect { events += it } }
        Thread.sleep(100)

        tts.say("你好")

        awaitUntil { events.any { it is TtsPlaybackEvent.Finished } }
        assertEquals(
            "第一条事件必须带上是哪一家在说 —— 引擎靠它把「悄悄降级」说出来",
            TtsPlaybackEvent.Started(providerName = provider.name),
            events.first(),
        )
        assertTrue(events.any { it is TtsPlaybackEvent.Finished })
    }

    @Test
    fun `speak 不等待播放结束`() = runBlocking {
        // 方案 §100 要求 7：speak 只负责启动，不能阻塞到播完
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider().apply { delayBeforeFirstChunkMs = 800 }
        val tts = engine(listOf(provider), player)

        val startedAt = System.currentTimeMillis()
        tts.say("你好")
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("speak 应当立刻返回，实际耗时 ${elapsed}ms", elapsed < 300)
        assertTrue("此时还没有音频写入", player.written.isEmpty())
    }

    @Test
    fun `合成与播放期间 isSpeaking 为 true`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider().apply { delayBeforeFirstChunkMs = 200 }
        val tts = engine(listOf(provider), player)

        tts.say("你好")

        awaitUntil { tts.isSpeaking() }
        awaitUntil { player.finishCount == 1 }
        awaitUntil { !tts.isSpeaking() }
    }

    @Test
    fun `空文本不做任何事`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider()
        val tts = engine(listOf(provider), player)

        tts.say("")
        tts.say("   ")
        Thread.sleep(100)

        assertTrue(provider.synthesizedTexts.isEmpty())
        assertEquals(0, player.finishCount)
    }

    // -----------------------------------------------------------------------
    // 一轮分多次交进来（流式早启动 TTS 的地基）
    // -----------------------------------------------------------------------

    @Test
    fun `追加的句子会接着播，不会把第一句掐掉`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = listOf(ByteArray(640)))
        val tts = engine(listOf(provider), player)

        tts.speak("恐龙很大。")
        val stopsAfterSpeak = player.stopCount

        tts.append("它们吃植物。")
        tts.endSpeech()

        awaitUntil { player.finishCount == 1 }

        assertEquals(
            "两句各合成一次，顺序不能乱",
            listOf("恐龙很大。", "它们吃植物。"),
            provider.synthesizedTexts,
        )
        assertEquals(
            "追加**不能**打断已经在说的那一句 —— 这是它与 speak 的唯一区别",
            stopsAfterSpeak,
            player.stopCount,
        )
        assertEquals(
            "两句写在同一个播放器会话里，中间不能 finish",
            1,
            player.finishCount,
        )
        assertEquals(1280, player.totalBytesWritten)
    }

    @Test
    fun `一轮里 Started 只发一次 —— 追加不会让状态机重来一轮`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = listOf(ByteArray(640)))
        val tts = engine(listOf(provider), player)

        val events = CopyOnWriteArrayList<TtsPlaybackEvent>()
        scope.launch { tts.playbackEvents().collect { events += it } }
        Thread.sleep(100)

        tts.speak("恐龙很大。")
        tts.append("它们吃植物。")
        tts.endSpeech()

        awaitUntil { events.any { it is TtsPlaybackEvent.Finished } }

        assertEquals(
            "Started 发两次的话，状态机会以为 AI 又开了一轮 —— 打断判定与指标都会跟着错",
            1,
            events.count { it is TtsPlaybackEvent.Started },
        )
        assertEquals(1, events.count { it is TtsPlaybackEvent.Finished })
    }

    @Test
    fun `某一句失败时，已经说出去的第一句不会重来一遍`() = runBlocking {
        val player = FakeAudioPlayer()
        val remote = FakeTtsProvider(name = "remote", chunks = listOf(ByteArray(640)))
        val local = FakeTtsProvider(
            name = "local",
            chunks = listOf(ByteArray(640)),
            kind = TtsProviderKind.LOCAL,
        )
        val tts = engine(listOf(remote, local), player)

        tts.speak("恐龙很大。")
        awaitUntil { remote.synthesizedTexts.size == 1 }

        // 第二句开始，远端坏掉
        remote.failWith = EngineException(EngineError.NetworkUnavailable)
        tts.append("它们吃植物。")
        tts.endSpeech()

        awaitUntil { player.finishCount == 1 }

        assertEquals(
            "落到本地那家时**只该有第二句** —— 把第一句重来一遍的话，" +
                "孩子会听到同一句话说了两遍",
            listOf("它们吃植物。"),
            local.synthesizedTexts,
        )
        assertEquals("第一句 + 本地那句，一共两块", 1280, player.totalBytesWritten)
    }

    @Test
    fun `还没开口就 append 会被丢掉`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider()
        val tts = engine(listOf(provider), player)

        tts.append("它们吃植物。")
        Thread.sleep(100)

        assertTrue(provider.synthesizedTexts.isEmpty())
        assertEquals(0, player.finishCount)
    }

    @Test
    fun `stop 之后 append 会被丢掉 —— 孩子刚打断，不能再冒出一句`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = List(10) { ByteArray(100) })
            .apply { delayBeforeFirstChunkMs = 200 }
        val tts = engine(listOf(provider), player)

        tts.speak("其实恐龙生活在很久很久以前。")
        // 必须等第一次合成真的开始再打断 —— 抢在它前面 stop 的话，
        // 测到的是「协程还没跑起来就被取消」，和「打断之后不再开口」是两回事。
        awaitUntil { provider.synthesizedTexts.size == 1 }
        tts.stop()
        tts.append("它们吃植物。")

        Thread.sleep(400)

        assertEquals(
            "打断之后不能再合成新的句子 —— 那正是「孩子刚把它打断，它又开口了」",
            listOf("其实恐龙生活在很久很久以前。"),
            provider.synthesizedTexts,
        )
    }

    @Test
    fun `endSpeech 之后 append 会被丢掉`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider()
        val tts = engine(listOf(provider), player)

        tts.say("恐龙很大。")
        tts.append("它们吃植物。")

        awaitUntil { player.finishCount == 1 }
        Thread.sleep(100)

        assertEquals(
            "这一轮已经说完了，后面迟到的句子不该被说出去",
            listOf("恐龙很大。"),
            provider.synthesizedTexts,
        )
    }

    @Test
    fun `没调 endSpeech 时不会永远卡住 —— 兜底超时会收尾`() = runBlocking {
        // 这条测的是**兜底**，不是正常路径：正常路径下调用方一定会调 endSpeech。
        //
        // 但漏了那一步的表现是「AI 说完了却再也不理我」，排查方向完全指不到
        // 「少调了一个方法」—— 所以必须有一层超时把它兜住。
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = listOf(ByteArray(640)))
        val tts = engine(
            listOf(provider),
            player,
            config = TtsConfig(totalTimeoutMs = 400, firstAudioTimeoutMs = 200),
        )

        tts.speak("恐龙很大。")
        // 刻意不调 endSpeech()

        awaitUntil { player.finishCount == 1 }
    }

    // -----------------------------------------------------------------------
    // 降级（方案 §67）
    // -----------------------------------------------------------------------

    @Test
    fun `远端不可用时直接走本地`() = runBlocking {
        val player = FakeAudioPlayer()
        val remote = FakeTtsProvider(name = "remote").apply { isAvailable = false }
        val local = FakeTtsProvider(name = "local")
        val tts = engine(listOf(remote, local), player)

        tts.say("你好")

        awaitUntil { player.finishCount == 1 }
        assertTrue("不应尝试不可用的远端", remote.synthesizedTexts.isEmpty())
        assertEquals(listOf("你好"), local.synthesizedTexts)
    }

    @Test
    fun `远端失败时自动切到本地`() = runBlocking {
        val player = FakeAudioPlayer()
        val remote = FakeTtsProvider(name = "remote").apply {
            failWith = EngineException(io.github.rockbenben.kidsai.util.EngineError.TtsFailed)
        }
        val local = FakeTtsProvider(name = "local")
        val tts = engine(listOf(remote, local), player)

        tts.say("你好")

        awaitUntil { player.finishCount == 1 }
        assertEquals(1, remote.synthesizedTexts.size)
        assertEquals(listOf("你好"), local.synthesizedTexts)
        assertTrue("降级时要先清掉远端残留的音频", player.stopCount >= 1)
    }

    @Test
    fun `全部失败时进入 Failed 并发出失败事件`() = runBlocking {
        val player = FakeAudioPlayer()
        val broken = FakeTtsProvider(name = "broken").apply {
            failWith = EngineException(io.github.rockbenben.kidsai.util.EngineError.TtsFailed)
        }
        val tts = engine(listOf(broken), player)

        val events = CopyOnWriteArrayList<TtsPlaybackEvent>()
        scope.launch { tts.playbackEvents().collect { events += it } }
        Thread.sleep(100)

        tts.say("你好")

        awaitUntil { events.any { it is TtsPlaybackEvent.Failed } }
        assertTrue(tts.state.value is TtsState.Failed)
        // 方案 §100 要求 8：失败后必须能恢复，也就是状态不能卡在 Speaking
        assertFalse(tts.isSpeaking())
    }

    @Test
    fun `没有 provider 时处于 Unavailable`() {
        val tts = engine(emptyList())

        assertEquals("disabled", tts.name)
        assertEquals(TtsState.Unavailable, tts.state.value)
        assertFalse(tts.isSpeaking())
    }

    @Test
    fun `Provider 顺序就是降级顺序`() = runBlocking {
        val player = FakeAudioPlayer()
        val first = FakeTtsProvider(name = "first").apply { isAvailable = false }
        val second = FakeTtsProvider(name = "second").apply { isAvailable = false }
        val third = FakeTtsProvider(name = "third")
        val tts = engine(listOf(first, second, third), player)

        tts.say("你好")

        awaitUntil { player.finishCount == 1 }
        assertEquals(listOf("你好"), third.synthesizedTexts)
    }

    // -----------------------------------------------------------------------
    // 打断（方案 §34 / §35 / §63）
    // -----------------------------------------------------------------------

    @Test
    fun `stop 会立即停止播放并发出 Stopped 事件`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider().apply { delayBeforeFirstChunkMs = 500 }
        val tts = engine(listOf(provider), player)

        val events = CopyOnWriteArrayList<TtsPlaybackEvent>()
        scope.launch { tts.playbackEvents().collect { events += it } }
        Thread.sleep(100)

        tts.say("其实恐龙生活在很久很久以前")
        awaitUntil { tts.isSpeaking() }

        val startedAt = System.currentTimeMillis()
        tts.stop()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("stop 必须是同步且快速的，实际 ${elapsed}ms", elapsed < 100)
        assertTrue("必须调用播放器的 stop", player.stopCount >= 1)
        assertFalse(tts.isSpeaking())
        awaitUntil { events.any { it is TtsPlaybackEvent.Stopped } }
    }

    @Test
    fun `stop 之后不会再写入音频`() = runBlocking {
        val player = FakeAudioPlayer()
        val provider = FakeTtsProvider(chunks = List(20) { ByteArray(100) })
            .apply { delayBeforeFirstChunkMs = 200 }
        val tts = engine(listOf(provider), player)

        tts.say("你好")
        tts.stop()
        val writtenAtStop = player.written.size

        Thread.sleep(400)
        assertEquals("被打断后不应继续写入", writtenAtStop, player.written.size)
    }

    @Test
    fun `空闲时 stop 是安全的`() {
        val tts = engine(listOf(FakeTtsProvider()))

        tts.stop()
        tts.stop()

        assertEquals(TtsState.Idle, tts.state.value)
    }

    // -----------------------------------------------------------------------
    // 会话绑定
    // -----------------------------------------------------------------------

    @Test
    fun `setSessionId 会传递给所有 provider`() {
        val first = FakeTtsProvider(name = "a")
        val second = FakeTtsProvider(name = "b")
        val tts = engine(listOf(first, second))

        tts.setSessionId("session_abc")

        assertEquals(listOf<String?>("session_abc"), first.boundSessionIds)
        assertEquals(listOf<String?>("session_abc"), second.boundSessionIds)
    }

    @Test
    fun `release 会关闭支持 AutoCloseable 的 provider`() {
        var closed = false
        val closable = object : TtsProvider, AutoCloseable {
            override val name: String = "closable"
            override val isAvailable: Boolean = true
            override fun synthesize(text: String, voiceId: String?, speechRate: Float) =
                kotlinx.coroutines.flow.emptyFlow<ByteArray>()

            override fun close() {
                closed = true
            }
        }
        val tts = engine(listOf(closable))

        tts.release()

        assertTrue(closed)
    }

    // -----------------------------------------------------------------------
    // 「谁在说」与「前面谁失败了」
    //
    // 这一组守的是**降级要看得见**：用户填了云端语音的密钥（抄错一位），
    // 引擎切到本机 TTS —— 行为是对的，但如果没人知道，
    // 孩子听到机械音而用户以为自己用的是云端的声音。
    // -----------------------------------------------------------------------

    /** 收一次播放里的事件。 */
    private suspend fun eventsOf(tts: DefaultTtsEngine): List<TtsPlaybackEvent> {
        val events = CopyOnWriteArrayList<TtsPlaybackEvent>()
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            tts.playbackEvents().collect { events += it }
        }
        return events
    }

    @Test
    fun `首块太慢而换了一家时，仍然要发 Started —— 否则引擎不知道自己在说话`() = runBlocking {
        // ## 这条守的是什么
        //
        // `Started` 不只是给界面看的，它负责三件事：
        // ```text
        // ① dispatch(AiSpeechStarted) → 状态机进 Speaking
        //    → barge-in 才有效（孩子插话能停下 AI）
        //    → VAD 阈值才抬高（方案 §36，防止 AI 被自己的声音触发）
        // ② ttsFallbackIssue → 「云端语音用不了，已经改用本机语音」那条横幅
        // ③ ttsProviderUsed → 调试面板上「实际用的是哪一家」
        // ```
        //
        // 而「首块太慢 → 换一家」这条路上，**一个字节都还没送出去**就把
        // `turn.firstChunkSeen` 置成了 true —— 于是换到下一家时
        // `if (!turn.firstChunkSeen)` 为假，`Started` **永远不发**：
        // 孩子听得到声音，而引擎以为自己没在说话。
        //
        // ⚠️ 现有的降级用例抓不到它 —— 那些用的是 `failWith`（在**第一块之前**
        // 就抛），所以标志位从来没被提前置过。这条必须用「吐得慢」，
        // 也就是**真的有一块音频、只是晚了**。
        val slowCloud = FakeTtsProvider(name = "slow-cloud").apply {
            delayBeforeFirstChunkMs = 300
        }
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val tts = engine(
            providers = listOf(slowCloud, local),
            // 把首块超时压到 100ms，测试才跑得快（真机上是 2 秒）
            config = TtsConfig(firstAudioTimeoutMs = 100),
        )

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil(3_000) { events.any { it is TtsPlaybackEvent.Started } }

        val started = events.filterIsInstance<TtsPlaybackEvent.Started>().single()
        assertEquals(
            "Started 要说清最后是哪一家出的声",
            "android-local",
            started.providerName,
        )
        assertTrue(
            "降级原因要写出来 —— 否则「已经改用本机语音」没人告诉用户，实际：${started.fallbackReason}",
            started.fallbackReason?.contains("slow-cloud") == true,
        )
    }

    @Test
    fun `首块超时按「这一家」算，不是按这一句 —— 否则第二家会被直接判死`() = runBlocking {
        // ⚠️ 这条是上一条的**反面**，两条必须一起看。
        //
        // 修「换一家时标志位没清」时，如果超时仍然按「这一句的开始时刻」算，
        // 第一家把时间用完之后，**后面每一家的第一块都必然已经超过 deadline**
        // → 整句直接判失败 → **孩子一句都听不到**（比不换还糟）。
        //
        // 所以超时必须按**这一次尝试**计时。这条用「播放器里真的写进了字节」
        // 来验 —— 只断言「发了 Started」的话，判失败那条路也走不到那里。
        val slowCloud = FakeTtsProvider(name = "slow-cloud").apply {
            delayBeforeFirstChunkMs = 300
        }
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val player = FakeAudioPlayer()
        val tts = engine(
            providers = listOf(slowCloud, local),
            player = player,
            config = TtsConfig(firstAudioTimeoutMs = 100),
        )

        tts.say("你好")

        awaitUntil(3_000) { player.written.isNotEmpty() }
        assertTrue(
            "换到本地那一家之后要真的出声，实际写了 ${player.written.size} 块",
            player.written.isNotEmpty(),
        )
        assertEquals(
            "出过声了就不该整轮报失败",
            false,
            tts.state.value is TtsState.Failed,
        )
    }

    @Test
    fun `第一条候选成功时没有降级原因`() = runBlocking {
        val provider = FakeTtsProvider(name = "cloud")
        val tts = engine(listOf(provider))

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil { events.any { it is TtsPlaybackEvent.Started } }

        val started = events.filterIsInstance<TtsPlaybackEvent.Started>().single()
        assertEquals("cloud", started.providerName)
        assertEquals("没失败就不该报降级", null, started.fallbackReason)
    }

    @Test
    fun `云端失败降级到本机时，事件里带上失败原因`() = runBlocking {
        // 这是本轮修的那件事。之前这里只有一个 `data object Started` ——
        // 引擎只知道「AI 开始说话了」，不知道**是谁在说**，
        // 于是「悄悄降级成本机机械音」在界面上完全不可见。
        val cloud = FakeTtsProvider(name = "direct:openai", failWith = EngineException(EngineError.TtsFailed))
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val tts = engine(listOf(cloud, local))

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil { events.any { it is TtsPlaybackEvent.Started } }

        val started = events.filterIsInstance<TtsPlaybackEvent.Started>().single()
        assertEquals("真正说话的是本机那家", "android-local", started.providerName)
        assertTrue(
            "降级原因里要能看出是哪一家失败了，实际：${started.fallbackReason}",
            started.fallbackReason?.contains("direct:openai") == true,
        )
    }

    @Test
    fun `「本来就不可用」不算降级 —— 否则每个没配云端的人都会看到横幅`() = runBlocking {
        // `isAvailable == false` 是「没配云端」这个**正常状态**（绝大多数用户）。
        // 把它记成降级原因的话，那些用户每次对话都会看到一条
        // 「云端语音用不了」—— 而他们本来就没打算用云端。
        val remote = FakeTtsProvider(name = "remote", isAvailable = false)
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val tts = engine(listOf(remote, local))

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil { events.any { it is TtsPlaybackEvent.Started } }

        val started = events.filterIsInstance<TtsPlaybackEvent.Started>().single()
        assertEquals("android-local", started.providerName)
        assertEquals("没配云端不是降级", null, started.fallbackReason)
    }

    @Test
    fun `降级原因里不能带出密钥`() = runBlocking {
        // 它会进降级横幅与诊断报告，而诊断报告是让用户**贴出来**的。
        // 供应商返回的正文里可能回显密钥，异常 message 里也可能带 URL 或请求体 ——
        // 所以只取**类型名**，不取 message。
        val cloud = FakeTtsProvider(
            name = "direct:openai",
            failWith = RuntimeException("HTTP 401 for Bearer sk-secret-key-12345"),
        )
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val tts = engine(listOf(cloud, local))

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil { events.any { it is TtsPlaybackEvent.Started } }

        val reason = events.filterIsInstance<TtsPlaybackEvent.Started>().single().fallbackReason
        assertTrue("降级原因不该是空的", reason?.contains("direct:openai") == true)
        assertFalse("降级原因里出现了疑似密钥的内容：$reason", reason!!.contains("sk-"))
        assertFalse("降级原因里不该带异常原文：$reason", reason.contains("Bearer"))
    }

    @Test
    fun `可恢复的失败要说人话，而不是把类型名丢给家长`() = runBlocking {
        // 这条横幅是给家长看的，而它的用途是「我该去改哪里」。
        // 直接写类型名（`AuthFailed`）对家长没有意义。
        val cloud = FakeTtsProvider(
            name = "direct:openai",
            failWith = EngineException(EngineError.AuthFailed),
        )
        val local = FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL)
        val tts = engine(listOf(cloud, local))

        val events = eventsOf(tts)
        tts.say("你好")
        awaitUntil { events.any { it is TtsPlaybackEvent.Started } }

        val reason = events.filterIsInstance<TtsPlaybackEvent.Started>().single().fallbackReason
        assertTrue(
            "要能看出是「密钥不对」这一类，实际：$reason",
            reason?.contains("密钥") == true,
        )
        assertFalse(
            "不该把内部类型名丢出来，实际：$reason",
            reason!!.contains("AuthFailed"),
        )
    }

    // -----------------------------------------------------------------------
    // 引擎模式：按 kind 筛选
    //
    // 「云端」有两种（自建后端 REMOTE、客户端直连 DIRECT），
    // 而用户能选的只有「用不用云端」—— 所以 REMOTE_ONLY 必须把两者都放行。
    //
    // ⚠️ 断言一律用「谁真的被调用了」，不用 `state == Idle`：
    // 初始状态本来就是 Idle，拿它当条件等于什么都没等（电平条件被过期值满足）。
    // -----------------------------------------------------------------------

    private fun threeKinds(): Triple<FakeTtsProvider, FakeTtsProvider, FakeTtsProvider> = Triple(
        FakeTtsProvider(name = "remote", kind = TtsProviderKind.REMOTE),
        FakeTtsProvider(name = "direct", kind = TtsProviderKind.DIRECT),
        FakeTtsProvider(name = "local", kind = TtsProviderKind.LOCAL),
    )

    /** 等这次说话**真的被某个 provider 接走**。 */
    private fun awaitSpoken(providers: List<FakeTtsProvider>) {
        awaitUntil(message = "没有任何 provider 被调用") {
            providers.any { it.synthesizedTexts.isNotEmpty() }
        }
    }

    @Test
    fun `自动模式下自建后端优先于客户端直连与本机`() = runBlocking {
        val (remote, direct, local) = threeKinds()

        val tts = engine(listOf(remote, direct, local), config = TtsConfig(mode = TtsEngineMode.AUTO))
        tts.say("你好")
        awaitSpoken(listOf(remote, direct, local))

        assertEquals(listOf("你好"), remote.synthesizedTexts)
        assertEquals(emptyList<String>(), direct.synthesizedTexts)
        assertEquals(emptyList<String>(), local.synthesizedTexts)
    }

    @Test
    fun `自动模式下自建后端不可用时落到客户端直连，而不是直接跳到本机`() = runBlocking {
        val (remote, direct, local) = threeKinds()
        remote.isAvailable = false

        val tts = engine(listOf(remote, direct, local), config = TtsConfig(mode = TtsEngineMode.AUTO))
        tts.say("你好")
        awaitSpoken(listOf(remote, direct, local))

        assertEquals(listOf("你好"), direct.synthesizedTexts)
        assertEquals(
            "用户填了密钥就该用云端的声音 —— 直接跳到本机等于白填",
            emptyList<String>(),
            local.synthesizedTexts,
        )
    }

    @Test
    fun `只用云端时不放行本机，但两种云端都放行`() = runBlocking {
        // 这是本轮新增的那条：以前 REMOTE_ONLY 只放行自建后端，
        // 于是「没搭后端、只填了密钥」的用户选了它之后**完全不出声** ——
        // 候选被筛空，而他会以为是自己密钥填错了。
        val (remote, direct, local) = threeKinds()
        remote.isAvailable = false

        val tts = engine(listOf(remote, direct, local), config = TtsConfig(mode = TtsEngineMode.REMOTE_ONLY))
        tts.say("你好")
        awaitSpoken(listOf(remote, direct, local))

        assertEquals("自建后端不可用，应当落到客户端直连", listOf("你好"), direct.synthesizedTexts)
        assertEquals("只用云端时不该碰本机语音", emptyList<String>(), local.synthesizedTexts)
    }

    @Test
    fun `只用云端且两种云端都不可用时，明确失败而不是偷偷用本机`() = runBlocking {
        val (remote, direct, local) = threeKinds()
        remote.isAvailable = false
        direct.isAvailable = false

        val tts = engine(listOf(remote, direct, local), config = TtsConfig(mode = TtsEngineMode.REMOTE_ONLY))
        tts.say("你好")

        // 注意这里等的是 **Unavailable** 而不是 Failed：两个云端候选
        // 都在 `isAvailable` 那一步就被跳过了，一次请求都没发出去 ——
        // 引擎把「一个候选都没有」和「候选试过但都失败」分成了两种状态。
        awaitUntil(message = "应当进入 Unavailable") { tts.state.value is TtsState.Unavailable }

        assertEquals(
            "用户明确说了「只用云端」，就不该在本机出声 —— " +
                "否则他会以为云端配好了",
            emptyList<String>(),
            local.synthesizedTexts,
        )
        assertEquals("不该去试已经声明不可用的云端", emptyList<String>(), remote.synthesizedTexts)
        assertEquals("不该去试已经声明不可用的云端", emptyList<String>(), direct.synthesizedTexts)
    }

    @Test
    fun `只用本机时不放行任何一种云端`() = runBlocking {
        val (remote, direct, local) = threeKinds()

        val tts = engine(listOf(remote, direct, local), config = TtsConfig(mode = TtsEngineMode.LOCAL_ONLY))
        tts.say("你好")
        awaitSpoken(listOf(remote, direct, local))

        assertEquals(listOf("你好"), local.synthesizedTexts)
        assertEquals("只用本机时语音不出设备", emptyList<String>(), remote.synthesizedTexts)
        assertEquals("只用本机时语音不出设备", emptyList<String>(), direct.synthesizedTexts)
    }
}
