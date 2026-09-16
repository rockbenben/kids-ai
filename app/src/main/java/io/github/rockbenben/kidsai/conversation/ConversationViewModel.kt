package io.github.rockbenben.kidsai.conversation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.rockbenben.kidsai.app.AppContainer
import io.github.rockbenben.kidsai.service.ConversationSessionLauncher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import androidx.lifecycle.viewModelScope

/**
 * UI 与引擎之间唯一的桥（方案 §69 / §103）。
 *
 * 两条边界：
 *
 * 1. **启停走 [ConversationSessionLauncher]，不直接调引擎。**
 *    直接调 `engine.start()` 会绕过前台服务，切后台后麦克风被系统切断，
 *    而且**不报错** —— 只是孩子说话再也没人回应，很难排查。
 *
 * 2. **[onCleared] 不会停止会话。**
 *    聊天状态属于 ConversationForegroundService，
 *    Activity 销毁（旋转、返回）不应该打断聊天（方案 §68 / §103 要求 10）。
 */
class ConversationViewModel(
    private val engine: ConversationEngine,
    private val session: ConversationSessionLauncher,
) : ViewModel() {

    val state: StateFlow<ConversationState> = engine.observeState()

    val debugState: StateFlow<ConversationDebugState> = engine.observeDebugState()

    /**
     * **只把降级提示挑出来**的窄流。
     *
     * ## 为什么不能直接订阅 [debugState]
     *
     * 引擎在音频路径上**每 32ms 一帧**就会更新一次调试状态（VAD 遥测），
     * 说话时还要再写一次「已送字节数」。而 `ConversationDebugState` 里带 `List`，
     * Compose 判它**不稳定** → 拿它当参数的界面**不可跳过** →
     * 整个对话页每帧重组（约 30~60 次/秒）。
     *
     * 后果不只是费电：**音频消费端跟不上生产端**，而 `AudioChunkBus` 的缓冲
     * 只有 8 块（160ms），一满就开始丢音频 —— 表现是孩子说的话漏字，
     * 而用户看到的只是一句「设备有点跟不上」。
     * （真机实测反馈：本地识别下「有很多音频片段被丢失」。）
     *
     * ## 这一条为什么安全
     *
     * 降级提示**很少变**（配置类的一次性、运行期的几次），
     * `distinctUntilChanged` 之后界面只在它真的变了时才重组。
     * 上游那个 `map` 仍然每帧跑，但它只是读一个属性 + 一次相等判断
     * （同一个实例走 `List.equals` 的 `o == this` 快路径），可以忽略。
     */
    val degradations: StateFlow<List<String>> = engine.observeDebugState()
        .map { it.degradations }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    /** 本次会话的对话记录。会话结束会清空。 */
    val transcript: StateFlow<List<io.github.rockbenben.kidsai.ai.ChatMessage>> = engine.observeTranscript()

    /** 开始聊天：启动前台服务，由服务去启动引擎。 */
    fun start() = session.start()

    /** 结束聊天：停掉前台服务，服务销毁时会释放音频资源。 */
    fun stop() = session.stop()

    /**
     * 打断 AI 说话。
     *
     * 这条路径**不**经过服务 —— 它不需要改变前台服务的状态，
     * 只是让 AI 立刻闭嘴（方案 §34），走引擎更直接。
     */
    fun interrupt() = engine.interrupt()

    companion object {
        /**
         * [degradations] 停止订阅后的保留时长。
         *
         * 和 `SettingsViewModel` 同一个取舍：界面短暂离开（旋转、切页）时
         * 不要让上游断掉，否则回来会闪一下空列表。
         */
        private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

        /** 从 [AppContainer] 里取依赖，避免在 UI 层出现任何底层音频类型。 */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConversationViewModel(
                    engine = container.conversationEngine,
                    session = container.conversationSession,
                )
            }
        }
    }
}
