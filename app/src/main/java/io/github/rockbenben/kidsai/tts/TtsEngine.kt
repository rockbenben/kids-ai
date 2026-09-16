package io.github.rockbenben.kidsai.tts

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * 语音合成抽象（方案 §33）。
 *
 * 三条硬性约束：
 *
 * 1. **三个方法都必须是同步的**（不是 `suspend`）。
 *
 *    - [speak] / [append] 只负责把文本**排队**，播放进度通过 [state] 与
 *      [playbackEvents] 汇报（方案 §100 要求 7：不允许阻塞到播放结束）。
 *      它们**必须**能在一个普通回调里被调用 —— 流式那条路上，
 *      句子是从「解析 SSE 的文本增量」的回调里交出来的，
 *      而那个回调签名是 `(String) -> Unit`，根本没法 `await`。
 *      让 [speak] 保持挂起的话，这条路上就只能把句子攒起来、
 *      等 `decide()` 返回之后再一起说 —— 那正是流式要消灭的等待。
 *    - [stop] 要满足 barge-in 的 < 300ms（方案 §34 / §35 / §63）：
 *      孩子一句「不是！」，AI 必须马上闭嘴，挂起函数要等协程调度，
 *      在这条路径上不可接受。
 *      （方案 §33 的示意把这两个都写成 `suspend`，这里按延迟要求做了调整。）
 *
 * 2. **一轮回复 = 若干次调用**：先 [speak] 起头，中途若干次 [append]，
 *    最后 [endSpeech] 收尾。这是为了让 TTS 的第一句合成与 LLM 的后续生成
 *    **重叠**（孩子感知到的首字延迟因此少掉一整个「等模型写完」的时间）。
 *    不想用流式时，一次 [speak] + 一次 [endSpeech] 就是完整的一轮。
 *
 * 3. **忘记调用 [endSpeech] 不会让对话卡死**，但会白白拖到兜底超时 ——
 *    见 [DefaultTtsEngine] 里那条会话级超时。
 */
interface TtsEngine {

    /** 实现名，仅用于日志与调试面板，不得用于业务分支。 */
    val name: String

    val state: StateFlow<TtsState>

    /**
     * 开始**新的一轮**，并说出第一句。
     *
     * 会先收掉还没结束的上一轮（正常流程里不会发生，防御性处理）。
     * 返回时**不代表**已经播完，只代表已经排上队。
     */
    fun speak(text: String)

    /**
     * 往**当前这一轮**再追加一句。
     *
     * 与 [speak] 的区别只有一点：它**不会**打断已经在说的内容，
     * 而是排在后面 —— 所以流式那条路上，后续句子用这个。
     *
     * 没有正在进行的轮次时（已经 [stop] 过、或者还没 [speak]）**什么都不做**：
     * 那说明这一轮已经被打断或已经结束，再说出去就是「孩子刚打断，AI 又开口了」。
     */
    fun append(text: String)

    /**
     * 告诉引擎：这一轮的文本**给完了**，可以收尾了。
     *
     * 不调用的话播放不会正常结束（要靠兜底超时才收），
     * 所以调用方应当在 `finally` 里保证它被执行。
     */
    fun endSpeech()

    /**
     * 立即停止合成与播放，并清空尚未播出的音频。
     *
     * 同步、无锁等待，专门服务于 barge-in 的 < 300ms 要求。
     */
    fun stop()

    fun isSpeaking(): Boolean

    /** 播放生命周期事件。ConversationEngine 靠它推进状态机。 */
    fun playbackEvents(): Flow<TtsPlaybackEvent>

    /**
     * 应用用户设置（方案 §71 的 speechRate / voiceId）。
     *
     * 默认什么都不做。真实实现应在会话开始前被调用。
     */
    fun configure(config: TtsConfig) = Unit

    /** 绑定会话 ID，让后端能把同一轮的 ASR / LLM / TTS 调用串起来（方案 §41）。 */
    fun setSessionId(sessionId: String?) = Unit

    /** 释放底层资源（进程退出 / 服务销毁时调用）。默认什么都不做。 */
    fun release() = Unit
}
