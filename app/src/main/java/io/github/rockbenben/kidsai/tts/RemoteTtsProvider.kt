package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.network.MessageType
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.ServerErrorOwner
import io.github.rockbenben.kidsai.network.ownerOf
import io.github.rockbenben.kidsai.network.WebSocketClient
import io.github.rockbenben.kidsai.network.WsCodec
import io.github.rockbenben.kidsai.network.WsFrame
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * 通过自建 Backend 的 WebSocket 通道做远程合成（方案 §33 / §38 / §100）。
 *
 * 协议时序：
 * ```text
 * 上行  tts.request  { sessionId, seq, text, payload = { speechRate, voiceId } }
 * 下行  tts.started  { }                    ← 可选
 *       Binary Frame（裸 PCM，方案 §40）      ← 可以有很多个，边合成边下发
 *       tts.finished { }                    ← 结束
 * ```
 *
 * 为什么要**流式**：方案 §57 要求 TTS first audio < 700ms。
 * 等整段合成完再传，首字延迟就等于整段合成时间，孩子早就走神了。
 *
 * 红线（方案 §45）：这里**只有**自建 Backend 的地址，不含任何第三方密钥。
 */
class RemoteTtsProvider(
    private val client: WebSocketClient,
    private val scope: CoroutineScope,
    private val format: AudioFormat = AudioFormat.PCM_16K_MONO,
) : TtsProvider {

    override val name: String = NAME

    override val kind: TtsProviderKind = TtsProviderKind.REMOTE

    override val isAvailable: Boolean
        get() = client.state.value == NetworkState.CONNECTED

    /** 由 [DefaultTtsEngine] 在会话开始时注入，便于后端串联日志（方案 §41）。 */
    @Volatile
    private var sessionId: String? = null

    override fun setSessionId(sessionId: String?) {
        this.sessionId = sessionId
    }

    private val sequence = AtomicLong(0)

    override fun synthesize(
        text: String,
        voiceId: String?,
        speechRate: Float,
    ): Flow<ByteArray> = channelFlow {
        if (client.state.value != NetworkState.CONNECTED) {
            throw EngineException(EngineError.TtsFailed)
        }

        val audio = Channel<ByteArray>(Channel.BUFFERED)

        // 收到的二进制帧就是 PCM（方案 §40）；文本帧负责收尾与报错。
        val collector: Job = launch {
            client.incoming().collect { frame ->
                when (frame) {
                    is WsFrame.Binary -> {
                        if (frame.bytes.isNotEmpty()) audio.trySend(frame.bytes)
                    }

                    is WsFrame.Text -> when (frame.envelope.type) {
                        MessageType.TTS_FINISHED -> audio.close()

                        MessageType.ERROR -> {
                            val error = WsCodec.parseError(frame.envelope)
                            Logger.w(TAG) { "TTS 报错：${error?.code} / ${error?.message}" }

                            // 同上（见 [ServerErrorOwner]）：别把别人的报错当成
                            // 自己这一段失败 —— 那会让「LLM 密钥错了」变成
                            // 「声音放不出来」。这一段另有 `tts.finished` 收尾，
                            // 所以忽略外来报错不会让它挂住。
                            if (error != null && ownerOf(error.code) == ServerErrorOwner.Tts) {
                                audio.close(EngineException(EngineError.TtsFailed))
                            }
                        }

                        else -> Unit
                    }
                }
            }
        }

        val request = WsCodec.ttsRequest(
            sessionId = sessionId.orEmpty(),
            seq = sequence.incrementAndGet(),
            text = text,
            voiceId = voiceId,
            speechRate = speechRate,
        )

        var completed = false
        try {
            if (!client.send(request)) {
                throw EngineException(EngineError.TtsFailed)
            }
            // 正常情况下这里会因为 tts.finished 而自然结束；
            // 被打断时协程被取消，循环抛 CancellationException，由上层处理。
            for (chunk in audio) {
                send(chunk)
            }
            completed = true
        } finally {
            collector.cancel()
            audio.close()
            if (!completed) {
                // 被打断了：必须告诉服务端别再发了。
                // 否则剩下的音频帧会一直飘过来，被**下一轮**的合成流程收走 ——
                // 孩子会听到上一句话的尾巴，而且很难判断是从哪来的。
                client.send(WsCodec.ttsStop(sessionId.orEmpty(), request.seq ?: 0L))
            }
        }
    }

    companion object {
        const val NAME = "remote"

        private const val TAG = "RemoteTts"
    }
}
