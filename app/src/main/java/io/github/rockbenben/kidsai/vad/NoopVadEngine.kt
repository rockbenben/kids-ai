package io.github.rockbenben.kidsai.vad

import io.github.rockbenben.kidsai.util.Logger

/**
 * Phase 1 占位实现：永远返回「没有人声」。
 *
 * 存在的意义：
 * - 让 ConversationEngine 的音频链路可以先接通、先跑起来；
 * - 让上层代码只依赖 [VadEngine] 接口；
 * - 让单元测试有一个确定性的基线。
 *
 * Phase 2 会用一个真正的本地 VAD（Silero VAD 等）替换它，
 * 替换时**不需要改动** ConversationEngine 的任何一行（方案 §15 / §82）。
 */
class NoopVadEngine : VadEngine {

    override val name: String = NAME

    override fun process(audio: ByteArray): VadResult {
        Logger.d(TAG) { "NoopVadEngine.process(${audio.size}B) -> silence" }
        return VadResult.Silence
    }

    override fun reset() = Unit

    companion object {
        const val NAME = "noop"

        private const val TAG = "NoopVad"
    }
}
