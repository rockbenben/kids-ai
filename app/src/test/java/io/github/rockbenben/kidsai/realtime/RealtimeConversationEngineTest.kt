package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.testutil.FakeAudioPlayer
import io.github.rockbenben.kidsai.testutil.FakeAudioRecorder
import io.github.rockbenben.kidsai.testutil.FakeRealtimeClient
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 实时语音引擎：**服务端事件 → 状态机**的映射。
 *
 * ## 为什么这一段最需要测
 *
 * 它是真机上最难查的一段：错了的表现只有「它不说话」或者「界面卡住」，
 * 而没有任何报错。所以这里让测试完全控制事件序列，逐条钉住映射。
 *
 * ## 一个绕不过的事实：全双工没有「一轮」的边界
 *
 * 这些用例描述的是**近似**映射（界面不会卡住、该停播时停播），
 * 而不是「每个状态精确对应一次轮次」—— 后者在实时协议下不存在。
 */
class RealtimeConversationEngineTest {

    private lateinit var scope: CoroutineScope
    private lateinit var client: FakeRealtimeClient
    private lateinit var recorder: FakeAudioRecorder
    private lateinit var player: FakeAudioPlayer

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        client = FakeRealtimeClient()
        recorder = FakeAudioRecorder()
        player = FakeAudioPlayer()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun engine(
        config: RealtimeConnectionConfig? = RealtimeConnectionConfig(
            url = "wss://example.test/v1/realtime?model=m",
            apiKey = "sk-test",
            session = RealtimeProtocol.SessionConfig(
                model = "m",
                instructions = "你是小伙伴。",
                voice = "marin",
            ),
        ),
    ) = RealtimeConversationEngine(
        client = client,
        recorder = recorder,
        player = player,
        configProvider = { config },
        scope = scope,
    )

    private suspend fun started(): RealtimeConversationEngine {
        val e = engine()
        e.start()
        awaitUntil(3_000) { e.observeState().value is ConversationState.Listening }
        return e
    }

    // -----------------------------------------------------------------------
    // 启动
    // -----------------------------------------------------------------------

    @Test
    fun `没配好时要说出来，而不是「点了开始没反应」`() = runBlocking {
        val e = engine(config = null)
        e.start()

        val state = e.observeState().value
        assertTrue("实际 $state", state is ConversationState.Error)
        assertTrue(
            "文案要指出去哪儿配：$state",
            (state as ConversationState.Error).message.contains("设置"),
        )
    }

    @Test
    fun `启动后进入监听状态`() = runBlocking {
        val e = started()
        assertTrue(recorder.isRecording)
        assertNotNull("必须真的去连了", client.lastConfig)
        e.stop()
    }

    @Test
    fun `连不上时报可恢复的错误，而不是崩掉`() = runBlocking {
        client.connectFailure = RuntimeException("connection refused")

        val e = engine()
        e.start()

        awaitUntil(3_000) { e.observeState().value is ConversationState.Error }
        val message = (e.observeState().value as ConversationState.Error).message

        // ## ⚠️ 这条断言 2026-09-19 **反过来了**
        //
        // 它原来断言的是 `message.contains("refused")` —— 也就是把
        // `t.message`（这里是 OkHttp 风格的英文原文）原样送给用户。
        // 而那句话会红字显示在会话界面上、还会进「复制诊断信息」（要贴出去的）。
        // 原文留给日志（`Logger.e(TAG, t)`），这里只留类名。
        assertTrue("不能是英文原文，实际：$message", !message.contains("refused"))
        assertTrue("要留下类名 —— 那是唯一能从用户手机上拿到的线索，实际：$message", message.contains("RuntimeException"))
        assertTrue("要指到设置里那一栏，实际：$message", message.contains("实时语音"))
    }

    @Test
    fun `握手还没完成时，一块音频都不送`() = runBlocking {
        // ## 这条守的是一个真实的时序
        //
        // `OkHttpRealtimeVoiceClient.connect()` 里 `newWebSocket()` 是
        // **立刻返回**的 —— 握手在后台做。那时候就送音频的话：
        // ```text
        // ws.send(audio)   → OkHttp 把消息排队（连接还没开）
        // onOpen           → ws.send(session.update)  ← 排在那些音频后面
        // ```
        // 于是开头那几十毫秒的音频在 `session.update` **之前**到达，
        // 服务端按**默认格式**解析它们。
        //
        // 对 OpenAI 影响小（默认输入正好是 24kHz），但 Qwen-Omni 的默认输入是
        // **16kHz**，而我们发 24kHz —— 开头那几个字会变成一段变调的噪声。
        client.holdInConnecting = true

        val e = engine()
        e.start()

        // 先推一块音频 —— 此刻握手还没完成，它**不该**被送出去。
        recorder.emitChunk(ByteArray(640))
        Thread.sleep(200)
        assertTrue(
            "握手没完成就送音频，会让它排在 session.update 前面：${client.appendedAudio.size} 块",
            client.appendedAudio.isEmpty(),
        )

        // 放行连接 —— 现在才该开始送。
        client.completeConnection()
        // ⚠️ 要等引擎真的走到 Listening（那是 `startUplink()` **之后**的一行）。
        // 不等的话，下面那块音频可能在订阅建立之前就推出去了 ——
        // 而 `audioFlow()` 是 replay=0 的，直接丢掉，测试就变成看运气。
        awaitUntil(3_000) { e.observeState().value is ConversationState.Listening }

        recorder.emitChunk(ByteArray(640))
        awaitUntil(3_000) { client.appendedAudio.isNotEmpty() }

        e.stop()
    }

    @Test
    fun `麦克风音频会被重采样到服务端要的采样率`() = runBlocking {
        // 麦克风是 16kHz，而服务端要 24kHz。不重采样的话，服务端听到的是
        // 被拉慢 1.5 倍的音频 —— 表现是「识别出来的话全是错的」，
        // 而日志里没有任何异常。
        val e = started()

        recorder.emitChunk(ByteArray(640))
        awaitUntil(3_000) { client.appendedAudio.isNotEmpty() }

        val sent = client.appendedAudio.first()
        assertEquals(
            "640 字节（20ms @16kHz）重采样到 24kHz 应当是 960 字节",
            960,
            sent.size,
        )
        e.stop()
    }

    // -----------------------------------------------------------------------
    // 服务端 VAD → 状态
    // -----------------------------------------------------------------------

    @Test
    fun `服务端说孩子开口了就进入「孩子在说」`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.SpeechStarted)
        awaitUntil(3_000) { e.observeState().value is ConversationState.ChildSpeaking }

        e.stop()
    }

    @Test
    fun `服务端说孩子说完了就进入「在想」`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.SpeechStarted)
        client.emit(RealtimeProtocol.ServerEvent.SpeechStopped)

        awaitUntil(3_000) { e.observeState().value is ConversationState.Thinking }
        e.stop()
    }

    @Test
    fun `收到第一块音频才开始播，并进入「AI 在说」`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.ResponseStarted)
        assertNull0("还没音频就不该开始播", player.startedFormat)

        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))

        awaitUntil(3_000) { player.startedFormat != null }
        assertEquals(
            "必须按服务端给的采样率播（24kHz），不是麦克风那个 16kHz",
            RealtimeProtocol.OUTPUT_SAMPLE_RATE_HZ,
            player.startedFormat!!.sampleRateHz,
        )
        assertTrue(e.observeState().value is ConversationState.Speaking)
        e.stop()
    }

    private fun assertNull0(message: String, value: Any?) {
        assertTrue(message, value == null)
    }

    @Test
    fun `AI 的话会边说边显示，而不是等整句说完`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))
        client.emit(RealtimeProtocol.ServerEvent.OutputTranscriptDelta("恐龙啊，"))

        awaitUntil(3_000) {
            (e.observeState().value as? ConversationState.Speaking)?.text == "恐龙啊，"
        }

        client.emit(RealtimeProtocol.ServerEvent.OutputTranscriptDelta("它们很大。"))
        awaitUntil(3_000) {
            (e.observeState().value as? ConversationState.Speaking)?.text == "恐龙啊，它们很大。"
        }

        e.stop()
    }

    @Test
    fun `回复结束会等音频播完再回到监听`() = runBlocking {
        // 不等的话，最后一个字会被切掉 —— 而那是**每句话**都发生的事，
        // 不是偶发。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))
        awaitUntil(3_000) { player.startedFormat != null }

        client.emit(RealtimeProtocol.ServerEvent.ResponseDone)
        awaitUntil(3_000) { e.observeState().value is ConversationState.Listening }

        assertEquals("必须调用 finish（它会等缓冲播完）", 1, player.finishCount)
        e.stop()
    }

    // -----------------------------------------------------------------------
    // 打断 —— 整个实时体验里最容易做错的一环
    // -----------------------------------------------------------------------

    @Test
    fun `孩子插话会立刻停播`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))
        awaitUntil(3_000) { player.startedFormat != null }
        val stopsBefore = player.stopCount

        client.emit(RealtimeProtocol.ServerEvent.SpeechStarted)
        awaitUntil(3_000) { player.stopCount > stopsBefore }

        assertTrue(e.observeState().value is ConversationState.ChildSpeaking)
        e.stop()
    }

    @Test
    fun `插话时会告诉服务端「孩子只听到这里」—— 而且用的是真实已播时长`() = runBlocking {
        // ## 这条守的是一个顺序
        //
        // 必须**先读「已播多久」再 stop()**。反过来的话，`stop()` 会释放
        // 底层播放器，`playedDurationMs()` 只能返回 0 ——
        // 发给服务端的 `audio_end_ms` 就是 0，意思是「一个字都没听到」，
        // 而孩子其实听了一半。服务端会把整句从历史里删掉，
        // 表现是「AI 突然不记得自己刚说过什么」。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.OutputItemStarted("item_abc"))
        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))
        awaitUntil(3_000) { player.startedFormat != null }

        player.playedMs = 1_200
        client.emit(RealtimeProtocol.ServerEvent.SpeechStarted)

        awaitUntil(3_000) { client.truncations.isNotEmpty() }
        assertEquals(listOf("item_abc" to 1_200L), client.truncations)
        e.stop()
    }

    @Test
    fun `还没开始播就被打断时不会发截断 —— 免得告诉服务端「一个字节都没播」`() = runBlocking {
        // 报 0 是有意义的（确实没播），但**没有 item id** 时不该发 ——
        // 那会让服务端去找一个不存在的输出项。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.SpeechStarted)
        awaitUntil(3_000) { e.observeState().value is ConversationState.ChildSpeaking }

        assertTrue("没有 item id 时不该发截断：${client.truncations}", client.truncations.isEmpty())
        e.stop()
    }

    @Test
    fun `回复被取消之后回到「孩子在说」，而不是「在听」`() = runBlocking {
        // 回到 Listening 的话，界面看起来像「没在听」—— 而孩子正在说话。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.ResponseCancelled)
        awaitUntil(3_000) { e.observeState().value is ConversationState.ChildSpeaking }

        e.stop()
    }

    @Test
    fun `UI 主动打断会同步停播并取消回复`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.AudioDelta(ByteArray(480)))
        awaitUntil(3_000) { player.startedFormat != null }

        e.interrupt()

        assertEquals("必须同步停播（打断是同步路径）", 1, player.stopCount)
        assertEquals("也要告诉服务端别再说下去了", 1, client.cancelCount)
        e.stop()
    }

    // -----------------------------------------------------------------------
    // 对话记录
    // -----------------------------------------------------------------------

    @Test
    fun `两边说的话都会进对话记录`() = runBlocking {
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.InputTranscriptDone("恐龙是什么"))
        client.emit(RealtimeProtocol.ServerEvent.OutputTranscriptDone("恐龙啊，它们很大。"))

        awaitUntil(3_000) { e.observeTranscript().value.size >= 2 }

        val messages = e.observeTranscript().value
        assertEquals(Role.CHILD, messages[0].role)
        assertEquals("恐龙是什么", messages[0].text)
        assertEquals(Role.AI, messages[1].role)
        assertEquals("恐龙啊，它们很大。", messages[1].text)
        e.stop()
    }

    @Test
    fun `空文本不会进对话记录`() = runBlocking {
        // 服务端在没有语音时会发一条空的转写完成事件 —— 记进去的话，
        // 对话记录里会出现空白气泡。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.InputTranscriptDone(""))
        client.emit(RealtimeProtocol.ServerEvent.OutputTranscriptDone(""))

        Thread.sleep(200)
        assertTrue("实际 ${e.observeTranscript().value}", e.observeTranscript().value.isEmpty())
        e.stop()
    }

    // -----------------------------------------------------------------------
    // 失败与生命周期
    // -----------------------------------------------------------------------

    @Test
    fun `服务端报错会进入可恢复的错误状态，但不回显原文`() = runBlocking {
        val e = started()

        // ## ⚠️ 这条断言 2026-09-19 **反过来了**
        //
        // 它原来断言的是 `message.contains("Invalid API key")` ——
        // 也就是把**服务商原文**原样送给用户。
        //
        // 而那句话有两个去处：
        // ```text
        // 1. 会话界面上以红字显示 —— 给家长 / 孩子看的
        // 2. lastError → 「复制诊断信息」—— 那份报告是要**贴出去**的
        // ```
        // 服务商的错误里**经常回显密钥**，所以这里喂的是**真实的 401 形状**。
        val upstream = "Incorrect API key provided: sk-proj-SECRET123456. " +
            "You can find your API key at https://platform.openai.com/account/api-keys."
        client.emit(RealtimeProtocol.ServerEvent.Failure(upstream))

        awaitUntil(3_000) { e.observeState().value is ConversationState.Error }
        val message = (e.observeState().value as ConversationState.Error).message

        assertTrue("不能回显密钥片段，实际：$message", !message.contains("sk-proj-SECRET123456"))
        assertTrue("服务商给的链接同理，实际：$message", !message.contains("platform.openai.com"))
        assertTrue("也不该是英文原文，实际：$message", !message.contains("Incorrect API key"))

        // ⚠️ 反面：只测「不含原文」的话，说一句空话也能过 ——
        // 而用户真正需要的是「该去改哪儿」。
        assertTrue("要归类成中文，实际：$message", message.contains("密钥"))
        assertTrue("要指到设置里那一栏的小节名，实际：$message", message.contains("实时语音"))

        e.stop()
    }

    @Test
    fun `额度用完不能被归到「密钥不对」那一支`() = runBlocking {
        // 反面：上一条写成「一律说密钥不对」也能过 ——
        // 那样用户按提示去改密钥，而真正的问题是额度用完了。
        val e = started()

        client.emit(RealtimeProtocol.ServerEvent.Failure("You exceeded your current quota"))

        awaitUntil(3_000) { e.observeState().value is ConversationState.Error }
        val message = (e.observeState().value as ConversationState.Error).message

        assertTrue("额度问题要指向额度，实际：$message", message.contains("额度"))
        assertTrue("别让用户去改密钥，实际：$message", !message.contains("密钥"))

        e.stop()
    }

    @Test
    fun `麦克风中途断掉会说出来`() = runBlocking {
        // 不说的话：麦克风死了，采集器不再产出任何音频，而界面一切正常 ——
        // 孩子说什么都没反应，而没有任何线索。
        val e = started()

        recorder.failWith("读取音频返回错误码 -3")

        awaitUntil(3_000) { e.observeState().value is ConversationState.Error }
        assertTrue(
            "降级横幅里也要有：${e.observeDebugState().value.degradations}",
            e.observeDebugState().value.degradations.any { it.contains("麦克风") },
        )
        e.stop()
    }

    @Test
    fun `停止会关掉连接与采集`() = runBlocking {
        val e = started()
        e.stop()

        awaitUntil(3_000) { e.observeState().value is ConversationState.Idle }
        assertTrue("要关掉实时连接", client.closeCount >= 1)
        assertFalse(recorder.isRecording)
    }

    // -----------------------------------------------------------------------
    // 可观测性
    // -----------------------------------------------------------------------

    @Test
    fun `调试状态里要能看出「这一场跑的是实时模式」`() = runBlocking {
        // 没有这一行的话，用户报告「慢」时我看不出他跑的是批式还是实时 ——
        // 而这两条路的优化方向完全相反。
        val e = started()

        val debug = e.observeDebugState().value
        assertTrue("实际 '${debug.realtimeProvider}'", debug.realtimeProvider.startsWith("realtime:"))
        assertEquals("REALTIME", debug.audioMode)
        assertTrue(
            "没有本地 VAD / ASR / 合成，那几栏要写明「不适用」而不是留空：" +
                "vad='${debug.vadProvider}' asr='${debug.asrProvider}' tts='${debug.ttsProvider}'",
            debug.vadProvider.contains("实时模式") &&
                debug.asrProvider.contains("实时模式") &&
                debug.ttsProvider.contains("实时模式"),
        )
        e.stop()
    }
}
