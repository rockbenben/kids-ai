package io.github.rockbenben.kidsai.realtime

/**
 * 把第三方实时接口报的错**归类**成一句中文，并且**刻意不回显原文**。
 *
 * ## 为什么不能回显
 *
 * [RealtimeProtocol.ServerEvent.Failure] 带的是**服务商原文**。那句话会：
 * ```text
 * fail(message) → ConversationState.Error(message) → 会话界面上以红字显示
 *              → 同时经 lastError 进「复制诊断信息」（用户要**贴出去**的）
 * ```
 * 而服务商的错误里**经常回显密钥**：OpenAI 的 401 就是
 * 「Incorrect API key provided: sk-proj-…」，后面还跟着一条 API keys 的链接。
 * 方案 §55 / §56：报告里只给长度与类型，不给内容。
 *
 * ## 为什么是「归类」而不是「一律说不知道」
 *
 * 「实时语音出错了」对用户没有用 —— 他不知道该改哪儿。
 * 三家最常见的失败（密钥 / 额度 / 模型名）**本地就能认出来**，
 * 认出之后可以指到具体那一栏。判据与 `EngineError.toUserMessage()` 同源：
 * **归因 ≠ 出路**，要指到具体的小节名。
 *
 * ⚠️ 匹配只看关键词，**不截取、不回显**任何原文片段 ——
 * 原文一律只进日志（调用处已经 `Logger.w`）。
 * 客户端直连那条路早就这么做了（`DirectOpenAiLlmProvider.failure()` 的注释
 * 写着「报错里可能带密钥回显」，且那条只进日志）；这里是同一件事的第二个落点。
 */
internal fun realtimeFailureText(message: String): String = when {
    message.contains("api key", ignoreCase = true) ||
        message.contains("api_key", ignoreCase = true) ||
        message.contains("unauthorized", ignoreCase = true) ||
        message.contains("401") ->
        "实时语音的密钥不对或没有权限 —— 去「设置 → 实时语音」重新填一次"

    message.contains("quota", ignoreCase = true) ||
        message.contains("rate limit", ignoreCase = true) ||
        message.contains("insufficient", ignoreCase = true) ||
        message.contains("429") ->
        // ⚠️ 「换一家」必须指到**设置里那一栏** —— 只写「换一家」的话，
        // 用户不知道该去哪儿换（这条是被 `RealtimeFailureTextTest` 逼出来的：
        // 那条用例要求每一支都出现「设置」+「实时语音」）。
        "实时语音的额度用完或请求太频繁 —— 稍后再试，或者去「设置 → 实时语音」换一家"

    message.contains("model", ignoreCase = true) &&
        (message.contains("not found", ignoreCase = true) ||
            message.contains("does not exist", ignoreCase = true) ||
            message.contains("404")) ->
        "这家不认这个模型名 —— 去「设置 → 实时语音」换一个"

    else -> "实时语音服务报了错 —— 去「设置 → 实时语音」看看这一栏配好了没有"
}
