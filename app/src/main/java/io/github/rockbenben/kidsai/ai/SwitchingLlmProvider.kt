package io.github.rockbenben.kidsai.ai

/**
 * 按当前配置在两条路之间切换。
 *
 * ```text
 * 用户填了自己的密钥 → 客户端直连供应商（密钥只在他自己手机上）
 * 没填               → 走自建 Backend（如果配了地址）
 * 都没有             → 安静地不回复，界面上由降级横幅说明原因
 * ```
 *
 * ## 为什么不能在构造时就定死
 *
 * 用户会在设置页里填密钥，也可能填完又删掉。构造时选一次的话，
 * 改完必须重启 App 才生效 —— 而那是用户完全看不到的一件事，
 * 他只会觉得「我填了但没用」。
 *
 * 所以判断放在**每次调用**里（[useDirect] 是个 lambda，不是快照）。
 */
class SwitchingLlmProvider(
    private val direct: LlmProvider,
    private val backend: LlmProvider,
    private val useDirect: () -> Boolean,
) : LlmProvider {

    override val name: String
        get() = if (useDirect()) direct.name else backend.name

    override suspend fun decide(
        request: LlmRequest,
        onSentence: (String) -> Unit,
    ): LlmResult = if (useDirect()) {
        direct.decide(request, onSentence)
    } else {
        backend.decide(request, onSentence)
    }
}
