package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatMessage
import kotlinx.coroutines.flow.StateFlow

/**
 * 整个应用的核心（方案 §7）。
 *
 * 它负责整个自动聊天生命周期：什么时候听、什么时候等、什么时候回复、
 * 什么时候打断、什么时候保持沉默。
 *
 * 依赖方向是单向的：
 * ```text
 * Activity → ViewModel → ConversationEngine → (Audio / VAD / ASR / Turn / AI / TTS)
 * ```
 * 反过来绝对不允许（方案 §94.8 / §94.9）。
 */
interface ConversationEngine {

    /** 开始聊天。重复调用是安全的。 */
    fun start()

    /** 结束聊天并释放音频资源。 */
    fun stop()

    /**
     * 立即打断 AI 说话（方案 §34 / §35）。
     *
     * ## ⚠️ 这是**用户主动**那条路，和 VAD 驱动的 barge-in 不是一回事
     *
     * ```text
     * 这条（UI 点「打断」）  没有确认窗口，同步停播放器 → 几毫秒内静音
     * VAD 驱动的 barge-in   要先确认「孩子真的说了话」：一个确认窗口
     *                       + 一次内容判定 —— 预算见
     *                       [ConversationConfig.interruptBudgetMs]
     * ```
     * 方案 §63 写的「< 300ms」指的是**前一条**。后一条被真机反馈**刻意推翻**过 ——
     * 用户要的是「很难被打断」，不是「停得快」，取舍写在
     * `VadConfig.aiSpeakingMinSpeechMs` 的注释里。
     *
     * ⚠️ 这里原来只有一句「确保 < 300ms 内静音」—— 读的人会以为整个项目的
     * 打断预算就是 300ms，而 `interruptBudgetMs` 早就是另一个数了。
     * **数字不写在这里，去看配置**（凡是手抄进注释的数字都会腐烂）。
     *
     * 实现要求：**同步**停掉播放器，不等协程调度。
     */
    fun interrupt()

    /** UI 唯一需要观察的状态源。 */
    fun observeState(): StateFlow<ConversationState>

    /** 调试面板数据（方案 §86）。正式版本可以不订阅。 */
    fun observeDebugState(): StateFlow<ConversationDebugState>

    /**
     * 本次会话的对话记录（孩子说的 + AI 说的）。
     *
     * **只在内存里，会话结束就清空**（方案 §55 / §56）。
     * 它只是为了让孩子和家长能看到刚才聊了什么 —— 不是持久化的历史。
     * 持久化与否由设置里的 saveHistory 决定，是另一回事。
     */
    fun observeTranscript(): StateFlow<List<ChatMessage>>

    /** 彻底释放（进程退出 / 服务销毁时调用）。 */
    fun release()
}
