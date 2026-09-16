package io.github.rockbenben.kidsai.ai.provider

import io.github.rockbenben.kidsai.ai.DecisionParser
import io.github.rockbenben.kidsai.ai.LlmDecisionPayload
import io.github.rockbenben.kidsai.ai.LlmProvider
import io.github.rockbenben.kidsai.ai.LlmRequest
import io.github.rockbenben.kidsai.ai.LlmResult
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 当前生效的 LLM 配置（用户在设置里选的）。
 *
 * @param providerId 供应商 id，见 [LlmProviderCatalog]
 * @param endpoint 实际请求地址（可能是用户覆盖过的）
 * @param model 实际模型名（可能是用户自己填的）
 * @param apiKey 用户的密钥。本地推理可以为空。
 */
data class LlmRuntimeConfig(
    val providerId: String,
    val endpoint: String,
    val model: String,
    val apiKey: String,
) {
    /** 能不能真的发请求。缺 endpoint 或缺密钥（且该供应商要求密钥）都不行。 */
    val usable: Boolean
        get() = endpoint.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || LlmProviderCatalog.byId(providerId).apiKeyOptional)
}

/**
 * **客户端直连** LLM 供应商（OpenAI 兼容的 chat completions）。
 *
 * ## 与 [io.github.rockbenben.kidsai.ai.RemoteLlmProvider] 的关系
 *
 * 那个走自建后端（密钥在服务端），这个直接连供应商（密钥是用户自己填的）。
 * 两者实现同一个 [LlmProvider] 接口，由装配层二选一 ——
 * 这正是「Provider 必须可以替换」这条设计要求的用处。
 *
 * ## 关于密钥
 *
 * 方案 §45 的红线是**密钥不能被打进 APK 里发出去**（APK 可以被反编译）。
 * 使用者自己填、存在本机，红线是守住的，而且密钥只影响他自己。
 * 所以这里读的是**运行时配置**，绝不接受任何硬编码的密钥。
 *
 * ## 两个真实存在的厂商差异
 *
 * 1. **`response_format: json_object` 不是所有厂商都支持**。不支持时返回 400。
 *    所以第一次带它、失败了就**去掉重试**一次 —— 而不是一开始就不带，
 *    因为带上的话模型更可能直接吐出合法 JSON。
 * 2. **有的模型拒绝非默认 temperature**（推理模型常见，会返回
 *    `Only the default (1) value is supported`）。所以默认**不发** temperature，
 *    让服务端用自己的默认值。
 */
class DirectOpenAiLlmProvider(
    /**
     * **运行时**读取配置。
     *
     * 不用构造时快照：用户会在设置页里改供应商和密钥，
     * 快照的话改完必须重启 App 才生效（而且不会有任何提示）。
     */
    private val configProvider: () -> LlmRuntimeConfig?,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val timeoutMs: Long = 15_000,
) : LlmProvider {

    /**
     * 名字里**带上当前模型名**。
     *
     * 调试面板的 `llm provider` 那一行和启动日志都读它。只写 `direct:deepseek`
     * 的话，用户改了「高级 → 模型名」之后**看不出实际用的是哪个模型** ——
     * 而那正是他要排查的事（「我改了模型怎么没生效」）。
     *
     * 模型名是用户可覆盖的（`LlmRuntimeConfig.model`），所以它属于
     * 「实际发生了什么」，而不是「目录里写了什么」—— 该出现在这里。
     *
     * ⚠️ 这里曾经有一个单独的 `LlmRuntimeConfig.displayName` 做同一件事，
     * 但**零消费者**（`grep displayName` 只有声明那一行）。
     * 一个算得出来却没人读的名字，比没有更糟：它让人以为界面上已经有了。
     * 现在合成一处，且只留这一处。
     */
    override val name: String
        get() = configProvider()?.let { "direct:${it.providerId} · ${it.model}" }
            ?: "direct:unconfigured"

    override suspend fun decide(
        request: LlmRequest,
        onSentence: (String) -> Unit,
    ): LlmResult {
        val config = configProvider()
        if (config == null || !config.usable) {
            // 没配好不是错误，是「还没配」——上层据此安静地不回复。
            // 界面上由降级横幅说明原因（见 AppContainer 的 degradationProvider）。
            return LlmResult.Unavailable
        }

        // 密钥里有非 ASCII 字符时**必须**在发请求之前拦下。
        //
        // 真实场景：用户从中文网页复制密钥，很容易带上全角空格或中文标点。
        // 不拦的话 OkHttp 会在构造请求时抛
        // `Unexpected char 0xXXXX in authorization value`，而那段代码里的
        // 兜底文案是「地址不合法」—— 用户会跑去查地址，方向完全错了。
        apiKeyProblem(config.apiKey)?.let { problem ->
            Logger.w(TAG) { "密钥不可用：$problem" }
            return LlmResult.Failure(EngineError.NetworkUnavailable, problem)
        }

        // ── 先试**流式** ──────────────────────────────────────────────
        //
        // 流式的意义是让引擎在**第一句**就绪时就能开始合成，
        // 而不是等模型把整段 JSON 生成完。token 数完全一样 —— 不额外花钱。
        //
        // 记下已经交出去的句子：失败回退时要用它判断「还能不能退」。
        val spokenSentences = mutableListOf<String>()
        val streamed = postStreaming(
            config,
            buildRequestBody(request, config, withJsonFormat = true, stream = true),
        ) { sentence ->
            spokenSentences += sentence
            onSentence(sentence)
        }

        if (streamed is Attempt.Ok) {
            // ⚠️ 已经逐句交出去过时，**不能再把整段交给 onSentence** ——
            // 那会把同一句话再说一遍（听起来像结巴）。
            //
            // 反过来，一句都没交出去（本机识别不给标点，切不出句子）时，
            // 必须照旧把整段交出去 —— 否则 AI 就一句话都不说了。
            val fullTextCallback: (String) -> Unit =
                if (spokenSentences.isEmpty()) onSentence else { _ -> }
            // ⚠️ `parseContent` 而不是 `parseSuccess` —— 流式累积出来的是
            // 「模型产出的那段内容」，不是整个响应信封。见 `parseContent` 的说明。
            return parseContent(streamed.body, fullTextCallback)
        }

        // ── 要不要退回非流式？两个条件都要满足 ──────────────────────
        //
        // **① 一句都还没说出去。** 已经说了几句再重来一遍的话，
        // 孩子会听到重复的前半句 —— 那比「这一轮失败」更糟
        // （他以为 AI 出问题了）。
        //
        // **② 这次失败**可能是 `stream: true` 引起的**。
        // ```text
        // Attempt.Failed             网络 / 不是 SSE → 值得退回试一次
        // HttpError(400)             请求不合法，可能就是不认 stream 字段 → 值得退
        // HttpError(401/403/404/429/5xx)
        //                            密钥错 / 模型不存在 / 额度用完 —— 换成
        //                            非流式**一样会失败**，白白多花一次往返
        // ```
        // 第二条件不是「优化」：不判它的话，每一次密钥错误都会发两次请求，
        // 而且第一次的失败信息会被第二次的覆盖掉 —— 用户看到的报错
        // 会指向「第二次请求没响应」，与真实原因无关。
        val worthFallingBack = streamed is Attempt.Failed ||
            (streamed is Attempt.HttpError && streamed.code == 400)

        if (spokenSentences.isNotEmpty() || !worthFallingBack) {
            Logger.w(TAG) {
                "流式没成（已说出 ${spokenSentences.size} 句，值得退回=$worthFallingBack），不再重试"
            }
            return when (streamed) {
                is Attempt.HttpError -> failure(
                    code = streamed.code,
                    reason = "HTTP ${streamed.code}",
                    body = streamed.body,
                )
                is Attempt.Failed -> streamed.toResult()
                is Attempt.Ok -> parseSuccess(streamed.body, onSentence) // 不可达
            }
        }

        // ── 退回非流式 ────────────────────────────────────────────────
        val response = post(config, buildRequestBody(request, config, withJsonFormat = true))

        return when (response) {
            is Attempt.Ok -> parseSuccess(response.body, onSentence)

            // 400 很可能是 `response_format` 不被支持 —— 去掉它再试一次。
            // 这是**真实存在**的厂商差异，不是防御性编程。
            is Attempt.HttpError if response.code == 400 ->
                when (val retry = post(config, buildRequestBody(request, config, withJsonFormat = false))) {
                    is Attempt.Ok -> parseSuccess(retry.body, onSentence)
                    is Attempt.HttpError -> failure(
                        code = retry.code,
                        reason = "HTTP ${retry.code}",
                        body = retry.body,
                    )
                    is Attempt.Failed -> retry.toResult()
                }

            is Attempt.HttpError -> failure(
                code = response.code,
                reason = "HTTP ${response.code}",
                body = response.body,
            )
            is Attempt.Failed -> response.toResult()
        }
    }

    // -----------------------------------------------------------------------

    private fun buildRequestBody(
        request: LlmRequest,
        config: LlmRuntimeConfig,
        withJsonFormat: Boolean,
        /**
         * 要不要 `stream: true`。
         *
         * ⚠️ 流式的**目的不是省 token**（token 一样多），而是让第一句
         * 早几百毫秒到 —— 引擎拿到第一句就能开始合成，不用等整段。
         */
        stream: Boolean = false,
    ): String = buildJsonObject {
        put("model", JsonPrimitive(config.model))
        // 刻意不发 temperature：推理模型会拒绝非默认值，而各家的默认值本来就合理。
        //
        // ⚠️ **也不发 `max_tokens`** —— 原来发的是 200，它有两个问题：
        //
        // ```text
        // ① OpenAI 的 GPT-5 / o 系列会以 400 拒绝它
        //    （"Unsupported parameter: 'max_tokens' ... Use 'max_completion_tokens' instead"）
        //    而 400 的重试只去掉 response_format，所以重试仍然 400 —— 那条路彻底不通。
        //    目录里 OpenAI 的默认模型就是 gpt-5.6-luna，等于**选 OpenAI 必然失败**。
        //
        // ② 推理模型把**推理 token 也算进 max_tokens** —— 200 个可能全被推理吃掉，
        //    于是 JSON 输出被截断 → 解析失败 → 回退成 SILENT → **AI 一声不响**。
        //    而「AI 不说话」在界面上与「它决定不说」长得一模一样。
        // ```
        //
        // 去掉它是安全的：**回复长度本来就有客户端硬约束**
        // （方案 §99 要求 7：超过 80 字在句末标点处断开），
        // 而且系统 Prompt 里也写了要短。少这个参数顶多多花一点输出 token，
        // 发错参数是整条路不通 —— 与 `AsrProviderSpec.supportsLanguageParam` 同一条道理。
        //
        // 守住这件事的是**测试**而不是这段注释
        // （`DirectOpenAiLlmProviderTest > 不发 max_tokens ...`）——
        // 这个项目的原话：「注释拦不住任何人，断言才拦得住」。
        // 一开始这里还留了一个恒为 false 的 `WITH_MAX_TOKENS` 开关，
        // 那是个**死分支**（永远不会执行），比注释更糟：读的人会以为它是可配的。
        if (withJsonFormat) {
            put("response_format", buildJsonObject { put("type", JsonPrimitive("json_object")) })
        }
        if (stream) {
            // 有些 OpenAI 兼容服务端要 `stream_options` 才在最后一块里带用量 ——
            // 我们不用用量，所以**不发它**：多一个字段就多一处不兼容的风险。
            put("stream", JsonPrimitive(true))
        }
        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", JsonPrimitive("system"))
                        put("content", JsonPrimitive(request.systemPrompt))
                    },
                )
                add(
                    buildJsonObject {
                        put("role", JsonPrimitive("user"))
                        put("content", JsonPrimitive(request.userPrompt))
                    },
                )
            },
        )
    }.toString()

    /**
     * 造请求。**两处共用**（普通 / 流式）—— 各写一份的话，
     * 「密钥要 trim」这类修在一处漏一处的概率是 100%。
     */
    private fun buildRequest(config: LlmRuntimeConfig, body: String): Request? = try {
        Request.Builder()
            .url(config.endpoint)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            // 在这里 trim，而不是只在 AiProviderSelection 里 trim ——
            // LlmRuntimeConfig 是公开的 data class，任何构造路径都可能
            // 带着首尾空格进来，而那个空格会让服务端 401。
            // 修在**真正使用的地方**，所有路径就都安全了。
            .apply {
                val key = config.apiKey.trim()
                if (key.isNotEmpty()) header("authorization", "Bearer $key")
            }
            .build()
    } catch (t: Throwable) {
        Logger.w(TAG, t) { "地址不合法：${t.message}" }
        null
    }

    private suspend fun post(config: LlmRuntimeConfig, body: String): Attempt =
        withContext(Dispatchers.IO) {
            val request = buildRequest(config, body)
                ?: return@withContext Attempt.Failed(
                    EngineError.NetworkUnavailable,
                    "地址不合法",
                )

            try {
                httpClient.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.isSuccessful) Attempt.Ok(text)
                    else Attempt.HttpError(response.code, text)
                }
            } catch (t: Throwable) {
                // 超时单独归类：上层对「超时」和「连不上」的兜底策略不同
                val error = if (t is java.io.InterruptedIOException) EngineError.LlmTimeout
                else EngineError.NetworkUnavailable
                Attempt.Failed(error, t.message ?: t::class.java.simpleName)
            }
        }

    /**
     * 流式请求：**边收边把新出现的完整句子交出去**。
     *
     * ## 为什么值得做（而它不额外花钱）
     *
     * 非流式要等模型把整段 JSON 生成完；而「孩子说完 → AI 开口」这条路上，
     * LLM 往返是最大的一块。流式让引擎在**第一句**就绪时就能开始合成 ——
     * token 数完全一样，只是早几百毫秒。
     *
     * ## 返回的是**累积的完整内容**
     *
     * 调用方照旧交给 `DecisionParser` 解析 ✓ —— 流式只影响「什么时候能开始说」，
     * 不影响「最终判定是什么」。
     *
     * @param onSentence 每切出一个完整句子调一次（在 IO 线程上，要快）
     */
    private suspend fun postStreaming(
        config: LlmRuntimeConfig,
        body: String,
        onSentence: (String) -> Unit,
    ): Attempt = withContext(Dispatchers.IO) {
        val request = buildRequest(config, body)
            ?: return@withContext Attempt.Failed(EngineError.NetworkUnavailable, "地址不合法")

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Attempt.HttpError(
                        response.code,
                        response.body?.string().orEmpty(),
                    )
                }

                // ⚠️ **不是 SSE 就退回**。
                //
                // 有些 OpenAI 兼容服务端不支持 `stream`，收到 `stream: true`
                // 却回一段普通 JSON。按 SSE 去读的话会一行都认不出来 ——
                // 累积出**空内容** → 解析不出决策 → **AI 一句话都不说**，
                // 而日志里只有一行「响应里没有内容」。
                //
                // 所以这里要主动判断，让调用方走非流式那条路。
                val contentType = response.header("content-type").orEmpty()
                if (!contentType.contains("event-stream", ignoreCase = true)) {
                    Logger.i(TAG) { "服务端没返回 SSE（content-type=$contentType），退回非流式" }
                    return@withContext Attempt.Failed(
                        EngineError.NetworkUnavailable,
                        "服务端不支持流式",
                    )
                }

                val source = response.body.source()
                val content = StringBuilder()
                val splitter = StreamingSentenceSplitter()
                var dataLines = 0

                while (true) {
                    // ⚠️ 用 `readUtf8Line` 按行读，不要 `readByteArray` 攒到最后 ——
                    // 后者等于没流式。
                    val line = source.readUtf8Line() ?: break
                    if (line.trim().startsWith("data:")) dataLines++
                    val delta = SseDeltaParser.deltaOf(line) ?: continue

                    content.append(delta)
                    for (sentence in splitter.acceptRawJson(content.toString())) {
                        onSentence(sentence)
                    }
                }

                // 兜底：content-type 说是 SSE，但一行 `data:` 都没有 ——
                // 那多半是内容类型标错了。同样退回非流式，别拿空内容当成功。
                if (dataLines == 0) {
                    Logger.w(TAG) { "响应标了 SSE 却没有任何 data 行，退回非流式" }
                    return@withContext Attempt.Failed(
                        EngineError.NetworkUnavailable,
                        "响应不是有效的 SSE",
                    )
                }

                Attempt.Ok(content.toString())
            }
        } catch (t: Throwable) {
            val error = if (t is java.io.InterruptedIOException) EngineError.LlmTimeout
            else EngineError.NetworkUnavailable
            Attempt.Failed(error, t.message ?: t::class.java.simpleName)
        }
    }

    /**
     * 解析成功响应。
     *
     * 解析不出来**保守地当作不回复**（方案 §29）——
     * 宁可沉默，也不要拿着半成品去回复孩子。
     */
    private fun parseSuccess(body: String, onSentence: (String) -> Unit): LlmResult {
        val content = try {
            json.parseToJsonElement(body).jsonObject["choices"]
                ?.let { runCatching { it.jsonArray }.getOrNull() }
                ?.firstOrNull()
                ?.jsonObject?.get("message")
                ?.jsonObject?.get("content")
                ?.jsonPrimitive?.contentOrNull
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "响应结构不符合预期" }
            null
        }

        if (content.isNullOrBlank()) {
            Logger.w(TAG) { "响应里没有内容，按不回复处理" }
            return LlmResult.Success(LlmDecisionPayload(action = "silent"))
        }

        return parseContent(content, onSentence)
    }

    /**
     * 解析**模型产出的那段内容**（不是整个响应信封）。
     *
     * ## ⚠️ 这个函数是 2026-09-18 抽出来的，因为流式那条路搞错了对象
     *
     * 流式累积出来的是 `choices[0].message.content` **本身**（也就是模型吐的
     * 那段 JSON 文本），而不是整个响应信封。直接把它交给
     * `parseSuccess` 的话，那个函数会去找 `choices[0].message.content` ——
     * 而那段内容里根本没有 `choices` 字段 → 取到 null →
     * **按「不回复」处理** → AI 一句话都不说，而日志里只有
     * 一行「响应里没有内容」。
     *
     * 抽出来之后两条路各走各的：非流式先剥信封再进来，流式直接进来 ✓。
     */
    private fun parseContent(content: String, onSentence: (String) -> Unit): LlmResult {
        val payload = DecisionParser.parse(content)
        if (payload == null) {
            Logger.w(TAG) { "模型输出解析不出决策（长度 ${content.length}），按不回复处理" }
            return LlmResult.Success(LlmDecisionPayload(action = "silent"))
        }

        // 直接 HTTP 拿的是整段，一次性交给回调。
        // 流式（SSE）能让 TTS 更早开始合成，是后续优化项 —— 见类注释。
        if (payload.text.isNotBlank()) onSentence(payload.text)
        return LlmResult.Success(payload)
    }

    /**
     * HTTP 错误 → 结构化的错误类型。
     *
     * ⚠️ 这里曾经**把所有 HTTP 错误都标成 [EngineError.LlmTimeout]** ——
     * 于是密钥填错（401）被报成「超时」，而超时的用户文案是
     * 「嗯，我想听你继续说。」（一句给孩子听的兜底话术，不是错误说明）。
     * 结果是：用户填错密钥 → AI 不说话 → 而他得到的唯一线索是一句莫名其妙的话。
     *
     * @param code HTTP 状态码
     */
    private fun failure(code: Int, reason: String, body: String): LlmResult {
        // 报错里可能带密钥回显，只截一小段并且不记 body 全文
        Logger.w(TAG) { "LLM 调用失败：$reason" }
        val error = when (code) {
            401, 403 -> EngineError.AuthFailed
            429 -> EngineError.QuotaExceeded
            else -> EngineError.Unknown("HTTP $code")
        }
        return LlmResult.Failure(error, "$reason ${body.take(200)}")
    }

    /** 一次 HTTP 尝试的结果。 */
    private sealed interface Attempt {
        data class Ok(val body: String) : Attempt
        data class HttpError(val code: Int, val body: String) : Attempt
        data class Failed(val error: EngineError, val message: String) : Attempt

        fun toResult(): LlmResult = when (this) {
            is Failed -> LlmResult.Failure(error, message)
            else -> LlmResult.Unavailable
        }
    }

    companion object {
        private const val TAG = "DirectLlm"

        /**
         * 密钥有什么问题？null 表示没问题。
         *
         * 做成公开的，是为了设置页能用**同一份判断**做输入校验 ——
         * 两边各写一份的话，一定会有一边先过期。
         *
         * ## 只报「修不了」的问题
         *
         * 首尾空格**刻意不报**：那是粘贴带来的，而我们在发请求前已经
         * `trim()` 掉了 —— 能替他修好的事情，报错只会变成误报，
         * 让用户以为自己的密钥是错的。
         *
         * 非 ASCII 字符则必须报：那是真的用不了（OkHttp 会拒绝这个请求头），
         * 而且我们没法猜他到底想填什么 —— 只能让他自己重新复制。
         */
        fun apiKeyProblem(apiKey: String): String? {
            val trimmed = apiKey.trim()
            if (trimmed.isEmpty()) return null

            val bad = trimmed.firstOrNull { it.code > 127 }
            if (bad != null) {
                // 写成一行：拆成两段拼接会被 lint 的 TextConcatSpace 当成
                // 「少了空格」，而中文本来就不需要空格 —— 那是给英文的规则。
                return "密钥里有一个非法字符「$bad」—— 多半是从网页复制时带上了全角空格或中文标点，请重新复制一次（密钥只包含字母、数字和连字符）"
            }
            return null
        }

        /**
         * 回复要短（方案 §99 要求 7）。
         *
         * 给 200 而不是更大：这个数字本身也是一种约束 ——
         * 给大了模型就更可能啰嗦，而孩子的注意力只有几秒。
         */
        // ⚠️ 这里**没有** `MAX_TOKENS` —— 它原来在，而且是有害的。
        // 理由写在 `buildRequestBody` 里，守卫在
        // `DirectOpenAiLlmProviderTest > 不发 max_tokens ...`。

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
