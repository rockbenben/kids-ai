package io.github.rockbenben.kidsai.ai.provider

import io.github.rockbenben.kidsai.util.AppJson
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 从**正在长出来的** JSON 里抠出 `text` 字段的值。
 *
 * ## 为什么需要它
 *
 * 流式返回时，模型是一个字一个字吐的，而它吐的是**整个 JSON**：
 * ```text
 * {"action":"resp  →  {"action":"response","text":"恐  →  …，"text":"恐龙很大。"}
 * ```
 * 想在「第一句说完」就把语音送出去，就必须能从**半截 JSON** 里读出
 * `text` 当前的值 —— 那正是这个函数做的事。
 *
 * ## 为什么不直接 `Json.parse`
 *
 * 半截 JSON 解析不出来（缺右花括号、字符串没闭合）。试「补上括号再解析」的话，
 * 字符串里的转义和中文都会出问题，而且每来一个字就解析一次整段，
 * 代价随长度增长。
 *
 * 这里用**字符扫描**：找到 `"text"` 这个键，再往后读字符串值，直到遇到一个
 * **没有转义的**引号。前缀（markdown 围栏、「好的，这是我的判断：」）一概不影响 ——
 * 因为我们不是在解析 JSON，只是在找那一段。
 *
 * ## ⚠️ 它故意**不**做校验
 *
 * 返回的是「当前看到的」值，可能还没结束。调用方要的是「能说了吗」，
 * 不是「这个 JSON 合法吗」—— 合法性由收完之后的 `DecisionParser` 保证。
 */
internal object StreamingTextExtractor {

    /** `"text"` 这个键。连引号一起找，避免命中别的含 text 的字段。 */
    private const val KEY = "\"text\""

    /**
     * @return 当前 `text` 的值；**还没出现这个键**时返回 `null`。
     *         （返回空串是有意义的：键出现了，但值还一个字都没有。）
     */
    fun extract(contentSoFar: String): String? {
        val keyAt = contentSoFar.indexOf(KEY)
        if (keyAt < 0) return null

        var i = keyAt + KEY.length
        i = skipWhitespace(contentSoFar, i)
        if (i >= contentSoFar.length || contentSoFar[i] != ':') return null
        i = skipWhitespace(contentSoFar, i + 1)
        if (i >= contentSoFar.length || contentSoFar[i] != '"') return null
        i++

        val out = StringBuilder()
        while (i < contentSoFar.length) {
            when (val c = contentSoFar[i]) {
                // 没有转义的引号 = 字符串结束（也可能只是还没长到这里，但我们只看已有的）。
                '"' -> return out.toString()

                '\\' -> {
                    i++
                    if (i >= contentSoFar.length) break
                    when (val esc = contentSoFar[i]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'u' -> {
                            // `\uXXXX` 要四个十六进制位。没收全就先原样留着，
                            // 等下一批数据到了再解 —— 提前乱猜会吐出一个错字。
                            if (i + 4 < contentSoFar.length) {
                                val code = contentSoFar.substring(i + 1, i + 5).toIntOrNull(16)
                                if (code != null) {
                                    out.append(code.toChar())
                                    i += 4
                                } else {
                                    out.append('\\').append(esc)
                                }
                            } else {
                                out.append('\\').append(esc)
                            }
                        }

                        // \" \\ \/ 这类：转义符后面的那个字符就是它本身。
                        else -> out.append(esc)
                    }
                }

                else -> out.append(c)
            }
            i++
        }

        // 走到末尾还没遇到收尾引号 —— 值还没说完，但已有的部分可以先用。
        return out.toString()
    }

    private fun skipWhitespace(s: String, from: Int): Int {
        var i = from
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }
}

/**
 * 把一段（还在长的）文本按句子切开。
 *
 * ## 为什么粒度是「句」
 *
 * ```text
 * 逐字说    → 语气被切碎，而且每个字都要发一次合成请求
 * 整段说完  → 又回到了原来的延迟
 * 按句说    → 第一句一到就能开始合成，后面的接上   ← 要的就是这个
 * ```
 *
 * ## 判据
 *
 * 只有**明确的句末标点**才算一句说完（`。！？!?` 和换行）。
 * ⚠️ **逗号不算** —— 「恐龙啊，」后面还有话，把它当一句送出去的话，
 * 合成出来会是收尾的降调，听起来像说完了。
 *
 * ⚠️ 本机识别（Vosk）**不给标点**，所以那条路上切不出句子 ——
 * 但那时全文本来就是一个片段，行为与现在一致（等整段）✓ 不会变差。
 */
internal object SentenceSplitter {

    private val ENDINGS = charArrayOf('。', '！', '？', '!', '?', '\n')

    /**
     * 一句话最长多少字就不再等标点了。
     *
     * 服务端偶尔整段不带标点（尤其是短回复），一直等就等于没有早启动。
     */
    private const val MAX_SENTENCE_CHARS = 40

    /** 切分结果。 */
    data class Split(
        /** 已经确定说完的句子（按顺序，已 trim）。 */
        val sentences: List<String>,
        /**
         * 为了切出 [sentences]，**消耗掉了输入的前多少个字符**。
         *
         * 调用方靠它记账：流式是一批一批来的，而每次拿到的都是
         * 「从头到现在」的全文 —— 不记这个数，同一句会被反复送出去。
         */
        val consumedChars: Int,
    )

    fun split(text: String): Split {
        val sentences = mutableListOf<String>()
        val current = StringBuilder()
        var consumed = 0

        for ((index, c) in text.withIndex()) {
            current.append(c)
            // 太长的也切 —— 见 MAX_SENTENCE_CHARS。
            if (c in ENDINGS || current.length >= MAX_SENTENCE_CHARS) {
                val sentence = current.toString().trim()
                if (sentence.isNotEmpty()) sentences += sentence
                current.clear()
                consumed = index + 1
            }
        }

        return Split(sentences = sentences, consumedChars = consumed)
    }
}

/**
 * 有状态的切句器：喂进「到目前为止的全文」，吐出**这一批新出现的**完整句子。
 *
 * ## 为什么必须有状态
 *
 * 流式的每一批给的都是**累积全文**（不是增量）。无状态地切的话，
 * 第一批切出的「你好。」在第二批还会被切出来一次 —— 于是同一句话
 * 被送进合成两次，听起来像结巴。
 *
 * ⚠️ 记账记的是**字符位置**而不是「已经送出去几句」：句子可能被
 * `trim` 掉空白，按句数记账会错位。
 */
internal class StreamingSentenceSplitter {

    private var consumedChars = 0

    /**
     * 一步到位：喂**原始（半截）JSON**，拿到这一批新出现的完整句子。
     *
     * ## 为什么要有这个入口（而不是让调用方自己先 extract）
     *
     * 因为它**很容易写错**，而且写错了不报错：
     * ```text
     * 把原始 JSON 直接喂给 accept()  → 切句器会把 {"text":" 也当成正文，
     *                                于是合成出来的是「{"text":"你好。」
     * ```
     * 这不是假设 —— 这个类的第一版测试就是这么写的，而断言直接把它暴露了。
     *
     * 分开两个函数是对的（各自可测），但**调用方只该看见这一个**。
     */
    fun acceptRawJson(contentSoFar: String): List<String> =
        accept(StreamingTextExtractor.extract(contentSoFar).orEmpty())

    /**
     * 喂**已经抠出来的文本**（不是原始 JSON）。
     *
     * @return 这一批**新**出现的完整句子（可能为空）。
     */
    fun accept(contentSoFar: String): List<String> {
        if (contentSoFar.length <= consumedChars) return emptyList()

        val split = SentenceSplitter.split(contentSoFar.substring(consumedChars))
        consumedChars += split.consumedChars
        return split.sentences
    }

    /** 重置（下一轮对话）。 */
    fun reset() {
        consumedChars = 0
    }
}

/**
 * 解析 SSE 的一行，取出这一块增量文本。
 *
 * ## 为什么单独一个纯函数
 *
 * SSE 的格式细节（`data: ` 前缀、`[DONE]` 结束标记、心跳空行、
 * 有些服务端不按行切）在真机上出错的表现是「一个字都收不到」——
 * 而那时没有任何报错，只有沉默。抽出来就能用**真实的服务端报文**测。
 *
 * @return 这一行的增量文本；不是数据行 / 是结束标记 / 解析不出来时返回 `null`
 */
internal object SseDeltaParser {

    private const val PREFIX = "data:"

    /** 流结束标记。**必须认它** —— 有些服务端不发完就断，靠它才能正常收尾。 */
    const val DONE = "[DONE]"

    fun deltaOf(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith(PREFIX)) return null

        val payload = trimmed.removePrefix(PREFIX).trim()
        if (payload.isEmpty() || payload == DONE) return null

        return try {
            val obj = AppJson.instance.parseToJsonElement(payload).jsonObject
            obj["choices"]
                ?.let { runCatching { it.jsonArray }.getOrNull() }
                ?.firstOrNull()
                ?.jsonObject
                ?.get("delta")
                ?.jsonObject
                ?.get("content")
                ?.jsonPrimitive
                ?.contentOrNull
        } catch (t: Throwable) {
            // 一条坏行不该让整段回复丢掉 —— 跳过它，下一行继续。
            null
        }
    }
}
