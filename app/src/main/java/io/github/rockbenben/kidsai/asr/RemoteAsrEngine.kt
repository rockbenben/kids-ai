package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.data.local.SessionIdFactory
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * 默认的 [AsrEngine] 实现：把会话级编排叠在一个 [AsrProvider] 之上。
 *
 * 它额外负责三件事（这些都不属于传输层）：
 * 1. **会话 ID 生命周期**：一次聊天一个 sessionId（方案 §41）；
 * 2. **pre-roll 拼接**：把「说话之前」的音频先送出去（方案 §89）；
 * 3. **异常兜底**：任何底层异常都不允许冒泡打断会话（方案 §84）。
 */
class RemoteAsrEngine(
    private val provider: AsrProvider,
    private val config: AsrConfig = AsrConfig(),
) : AsrEngine {

    override val name: String get() = provider.name

    override val state: StateFlow<AsrState> get() = provider.state

    private var currentSessionId: String? = null

    override val sessionId: String? get() = currentSessionId

    private var utteranceOpen = false

    override suspend fun start() {
        val id = currentSessionId ?: SessionIdFactory.create().also { currentSessionId = it }
        utteranceOpen = false
        try {
            provider.open(id)
        } catch (t: Throwable) {
            // 方案 §84：开不了 ASR 会话，本地 VAD 与状态机仍然要能跑。
            Logger.e(TAG, t) { "ASR 会话启动失败，本次会话将没有识别结果" }
        }
    }

    override suspend fun stop() {
        try {
            provider.close()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "ASR 会话关闭失败" }
        }
        utteranceOpen = false
        currentSessionId = null
    }

    override fun beginUtterance(preRoll: ByteArray) {
        if (utteranceOpen) return
        utteranceOpen = true

        provider.beginUtterance()

        if (preRoll.isNotEmpty()) {
            // 方案 §89：pre-roll 必须在正式音频之前送出，否则第一个字就丢了。
            config.split(preRoll).forEach { provider.sendAudio(it) }
            Logger.d(TAG) { "已补发 pre-roll ${preRoll.size} 字节" }
        }
    }

    override fun sendAudio(audio: ByteArray) {
        if (!utteranceOpen) return
        provider.sendAudio(audio)
    }

    override fun endUtterance() {
        if (!utteranceOpen) return
        utteranceOpen = false
        provider.endUtterance()
    }

    override fun results(): Flow<AsrResult> = provider.results()

    private companion object {
        const val TAG = "AsrEngine"
    }
}

/**
 * 未配置后端时使用的实现（方案 §84）。
 *
 * 它把状态明确标成 [AsrState.NotConfigured]，而不是假装在连接。
 * 这样 VAD、状态机、UI 全部照常工作，只是没有识别文本。
 */
class DisabledAsrEngine(
    private val reason: String = "未配置后端地址",
) : AsrEngine {

    override val name: String = NAME

    override val sessionId: String? = null

    private val _state = MutableStateFlow<AsrState>(AsrState.NotConfigured)

    override val state: StateFlow<AsrState> = _state.asStateFlow()

    override suspend fun start() {
        Logger.i(TAG) { "ASR 未启用（$reason），本次仅本地 VAD 工作" }
    }

    override suspend fun stop() = Unit

    override fun beginUtterance(preRoll: ByteArray) = Unit

    override fun sendAudio(audio: ByteArray) = Unit

    override fun endUtterance() = Unit

    override fun results(): Flow<AsrResult> = emptyFlow()

    private companion object {
        const val TAG = "Asr"
        const val NAME = "disabled"
    }
}
