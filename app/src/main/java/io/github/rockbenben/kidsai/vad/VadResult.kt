package io.github.rockbenben.kidsai.vad

/**
 * VAD 的输出（方案 §14）。
 *
 * 只有两个字段，而且**故意**只有两个字段。
 * VAD 只回答「这一段音频里有没有明显的人声」，
 * 绝不回答「孩子是不是说完了」——那是 TurnDetector 的职责（方案 §2.1）。
 */
data class VadResult(
    val speech: Boolean,
    val confidence: Float,
) {
    companion object {
        val Silence = VadResult(speech = false, confidence = 0f)

        // ⚠️ 这里**刻意没有** `Speech`。
        //
        // 它曾经存在（`VadResult(speech = true, confidence = 1f)`），而且没人用 ——
        // 没人用是对的：三个 VAD 引擎都直接构造带**真实**置信度的结果
        // （`EnergyVadEngine` 用能量算、`SileroVadModel` 用模型输出）。
        //
        // 一旦有人图省事用了它，上报的就是一个**编出来的 1.0**：
        // 调试面板会显示 `1.000`，而方案里「TurnDetector 要考虑置信度」
        // 这条规则会拿这个假数字去做决定。这正是这个项目已经踩过一次的坑
        // （三条 ASR 路里两条填常数置信度）。
        //
        // 所以它不是「暂时没用到」，而是**不该存在** —— 删掉比留着安全。
    }
}
