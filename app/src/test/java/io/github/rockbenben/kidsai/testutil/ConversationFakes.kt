package io.github.rockbenben.kidsai.testutil

import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationEngine
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.service.ConversationSessionLauncher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 记录调用的假引擎。 */
internal class FakeConversationEngine : ConversationEngine {

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
    private val _debug = MutableStateFlow(ConversationDebugState())
    private val _transcript = MutableStateFlow<List<ChatMessage>>(emptyList())

    var startCount: Int = 0
        private set

    var stopCount: Int = 0
        private set

    var interruptCount: Int = 0
        private set

    var releaseCount: Int = 0
        private set

    override fun start() {
        startCount++
    }

    override fun stop() {
        stopCount++
    }

    override fun interrupt() {
        interruptCount++
    }

    override fun observeState(): StateFlow<ConversationState> = _state.asStateFlow()

    override fun observeDebugState(): StateFlow<ConversationDebugState> = _debug.asStateFlow()

    override fun observeTranscript(): StateFlow<List<ChatMessage>> = _transcript.asStateFlow()

    override fun release() {
        releaseCount++
    }

    fun emitState(state: ConversationState) {
        _state.value = state
    }

    /**
     * 推一份调试状态。
     *
     * 用来复现真实场景里「引擎**每 32ms 一帧**就更新一次调试状态」这件事 ——
     * 界面上那些「每帧重组」的问题就是被它拖出来的。
     */
    fun emitDebug(state: ConversationDebugState) {
        _debug.value = state
    }
}

/** 记录调用的假会话启动器。 */
internal class FakeConversationSessionLauncher : ConversationSessionLauncher {

    var startCount: Int = 0
        private set

    var stopCount: Int = 0
        private set

    override fun start() {
        startCount++
    }

    override fun stop() {
        stopCount++
    }
}
