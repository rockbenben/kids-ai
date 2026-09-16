package io.github.rockbenben.kidsai.asr.device

import io.github.rockbenben.kidsai.util.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 解析 Vosk 的输出。
 *
 * ## 为什么单独一个对象
 *
 * 它是**纯函数**，不依赖任何 Vosk 类型，所以可以直接在 JVM 单元测试里覆盖。
 * 放在 `VoskAsrProvider` 里的话，引用它的类会连带加载 Vosk 的类
 * （而 Vosk 底层是 JNA + 原生库，JVM 测试环境里不一定装得上）——
 * 那样这一步就变成了「只能靠真机验证」，而它恰恰是
 * 「识别结果到底有没有解析对」的关键一步。
 *
 * ## Vosk 的输出形态
 *
 * ```json
 * {"partial": "爸爸今天给我"}      ← 中间结果，键是 partial
 * {"text": "爸爸今天给我买了一个奥特曼"}  ← 最终结果，键是 text
 * ```
 *
 * 解析失败返回 null 而不是抛异常：一次解析失败不该打断整段识别。
 */
internal object VoskResultParser {

    private const val TAG = "VoskParser"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * @param key 中间结果是 `"partial"`，最终结果是 `"text"`
     * @return 去掉首尾空白的文本；没有内容或解析失败返回 null
     */
    fun text(raw: String, key: String): String? = runCatching {
        val root = json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching null
        // 只接受**真正的 JSON 字符串**。
        //
        // 不能只看「是不是 JsonPrimitive」：数字和 null 也都是它，
        // 而它们的 `.content` 会返回字面量（null 会返回字符串 "null"）——
        // 那样 {"text": null} 会被当成识别出了「null」这个词。
        (root[key] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }.getOrElse {
        Logger.w(TAG, it) { "解析 Vosk 输出失败（长度 ${raw.length}）" }
        null
    }

    /**
     * 从最终结果里算**平均置信度**；拿不到就返回 null。
     *
     * ⚠️ **前提：创建识别器时必须 `setWords(true)`。**
     * Vosk 默认 `words = false`，那种情况下最终结果只有 `{"text": "..."}`，
     * **没有 `result` 数组** —— 这个方法会一直返回 null（置信度恒为「未知」）。
     * 不会崩，也不会报错，只是那个数字永远拿不到。
     *
     * Vosk 的最终结果长这样（逐词带 `conf`）：
     * ```json
     * {"text":"你好世界","result":[
     *   {"conf":0.976,"start":0.60,"end":1.02,"word":"你好"},
     *   {"conf":0.955,"start":1.02,"end":1.44,"word":"世界"}]}
     * ```
     * 逐词取平均，比「写一个固定的 0.85」有意义得多 —— 固定值会让调试面板上
     * 出现一个**看起来是测量结果**的常数，而方案 §20 又要求 TurnDetector 考虑
     * 置信度：拿一个编出来的数去参与判断，比没有这个数更糟。
     *
     * 拿不到时（空文本、没有 `result` 数组、字段缺失）返回 **null 而不是退回
     * 一个默认值**：null 在 [io.github.rockbenben.kidsai.asr.AsrResult] 里表示「未知」，
     * 下游必须先显式处理它。
     */
    fun averageConfidence(raw: String): Float? = runCatching {
        val root = json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching null
        val results = root["result"] as? JsonArray ?: return@runCatching null

        val confidences = results.mapNotNull { element ->
            val conf = (element as? JsonObject)?.get("conf") as? JsonPrimitive
                ?: return@mapNotNull null
            // 只认数字：`isString` 的 content 会把 JSON 的 null 变成字面量 "null"
            // （这类坑在这个项目里踩过），字符串形式的 "0.9" 也是另一种形状。
            conf.takeIf { !it.isString }?.content?.toFloatOrNull()
        }

        if (confidences.isEmpty()) null else confidences.average().toFloat()
    }.getOrElse {
        Logger.w(TAG, it) { "解析 Vosk 置信度失败（长度 ${raw.length}）" }
        null
    }
}
