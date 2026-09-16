package io.github.rockbenben.kidsai.data.settings

/**
 * AI 回复长度偏好（方案 §72）。
 *
 * 默认 [SHORT]。**不要**默认生成长文章。
 */
enum class ResponseLength(
    val label: String,
    val promptHint: String,
) {
    SHORT("短", "普通聊天只说 1~2 句话。"),
    MEDIUM("中", "普通聊天不超过 3 句话。"),
    LONG("长", "只有在解释复杂知识时才可以稍微长一点。"),
}
