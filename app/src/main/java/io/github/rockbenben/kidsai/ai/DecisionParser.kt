package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.util.AppJson
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 解析 LLM 的结构化输出（方案 §29）。
 *
 * 模型经常会「好心」地把 JSON 包在 markdown 代码块里，或者在前面加一句
 * 「好的，这是我的判断：」。这些都必须容错，否则一次格式抖动就会让整轮对话失败。
 *
 * 解析策略（由严到宽）：
 * ```text
 * 1. 直接当 JSON 解析
 * 2. 剥掉 ```json ... ``` 代码块再解析
 * 3. 截取第一个 { 到最后一个 } 再解析
 * 4. 全都失败 → 保守地当作 SILENT（方案 §29：宁可不说，也不乱说）
 * ```
 */
object DecisionParser {

    private const val TAG = "DecisionParser"

    /**
     * @return 解析成功返回 payload；失败返回 `null`（调用方应当按 SILENT 处理）。
     */
    fun parse(raw: String): LlmDecisionPayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        extractJson(text)?.let { json ->
            parseJson(json)?.let { return it }
        }

        Logger.w(TAG) { "无法解析 LLM 输出（长度 ${text.length}），按不回复处理" }
        return null
    }

    /**
     * 从可能包含 markdown / 前后缀的文本里抠出 JSON 对象。
     */
    internal fun extractJson(text: String): String? {
        // 1. 本身就是 JSON
        if (text.startsWith("{")) {
            balancedJson(text)?.let { return it }
        }

        // 2. markdown 代码块
        val fenceStart = text.indexOf("```")
        if (fenceStart >= 0) {
            val afterFence = text.indexOf('\n', fenceStart)
            if (afterFence >= 0) {
                val fenceEnd = text.indexOf("```", afterFence)
                if (fenceEnd > afterFence) {
                    val inner = text.substring(afterFence + 1, fenceEnd).trim()
                    balancedJson(inner)?.let { return it }
                }
            }
        }

        // 3. 第一个 { 到最后一个 }
        val first = text.indexOf('{')
        val last = text.lastIndexOf('}')
        if (first >= 0 && last > first) {
            balancedJson(text.substring(first, last + 1))?.let { return it }
        }

        return null
    }

    /**
     * 取从第一个 `{` 开始、括号配平的那一段。
     *
     * 为什么不直接截到最后一个 `}`：模型有可能在 JSON 之后又补一段解释文字，
     * 里面也带 `}`，那样截出来的就不是合法 JSON 了。
     */
    private fun balancedJson(text: String): String? {
        var depth = 0
        var inString = false
        var escaped = false

        for (index in text.indices) {
            val char = text[index]
            when {
                escaped -> escaped = false
                char == '\\' && inString -> escaped = true
                char == '"' -> inString = !inString
                inString -> Unit
                char == '{' -> depth++
                char == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(0, index + 1)
                }
            }
        }
        return null
    }

    private fun parseJson(json: String): LlmDecisionPayload? = try {
        AppJson.instance.decodeFromString<LlmDecisionPayload>(json).normalized()
    } catch (_: Throwable) {
        // 字段类型不符时退一步：手工取字段，能救回多少算多少。
        parseLeniently(json)
    }

    /**
     * 宽松解析：模型的 `confidence` 有时是字符串、`action` 有时是大写，
     * 严格反序列化会整条失败，但内容其实是有用的。
     */
    private fun parseLeniently(json: String): LlmDecisionPayload? = try {
        val element = AppJson.instance.parseToJsonElement(json) as? JsonObject ?: return null
        val action = element["action"].textOrNull() ?: return null

        LlmDecisionPayload(
            action = action,
            text = element["text"].textOrNull().orEmpty(),
            emotion = element["emotion"].textOrNull(),
            shouldContinueListening = element["should_continue_listening"]
                .textOrNull()
                ?.toBooleanStrictOrNull()
                ?: true,
        ).normalized()
    } catch (_: Throwable) {
        null
    }

    /**
     * 规范化：
     * - `action` 无法识别 → SILENT（方案 §29 的四种取值之外一律保守处理）；
     * - `action` 需要文本但文本为空 → SILENT，避免播放一句空话。
     */
    private fun LlmDecisionPayload.normalized(): LlmDecisionPayload {
        val parsedAction = ResponseAction.fromWire(action)
        val trimmedText = text.trim()

        val needsText = parsedAction != ResponseAction.SILENT
        if (needsText && trimmedText.isEmpty()) {
            return copy(action = ResponseAction.SILENT.name.lowercase(), text = "")
        }

        return copy(action = parsedAction.name.lowercase(), text = trimmedText)
    }

    private fun JsonElement?.textOrNull(): String? =
        (this as? JsonPrimitive)?.content?.takeIf { it != "null" }
}
