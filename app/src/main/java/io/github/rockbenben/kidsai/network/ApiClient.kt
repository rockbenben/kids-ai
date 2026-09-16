package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 后端的自述：当前实际在用哪些 Provider，以及有哪些降级项。
 *
 * 为什么要让客户端知道这件事：后端默认跑的是 **mock ASR** ——
 * 它会从固定台词里取句子。也就是说孩子说什么，屏幕上都会出现
 * 「爸爸今天给我买了一个奥特曼」。
 *
 * 用户在 App 里看到的是「识别完全不对」，而**真正的原因在后端**。
 * 客户端不主动去问，这个信息就永远传不过来。
 */
data class BackendHealth(
    val asr: String,
    val llm: String,
    val tts: String,
    /** 每一处降级的原因，后端已经写成人话。为空表示全部按预期工作。 */
    val degradations: List<String>,
)

/**
 * 与自建 Backend 的 HTTP 客户端（方案 §38）。
 *
 * 红线（方案 §45）：这里**只有**自建 Backend 的地址，
 * 任何第三方 ASR / LLM / TTS 的 API Key 都不允许出现在客户端。
 */
class ApiClient(
    private val serverUrl: String,
    private val httpClient: OkHttpClient = defaultClient(),
) {

    /**
     * 拉取后端自述。
     *
     * 失败返回 null（网络不通 / 后端没起来 / 地址不对）—— 调用方据此
     * 什么都不做即可：连不上这件事由 WebSocket 那侧负责报出来，
     * 两边都报会变成两条重复的提示。
     */
    suspend fun fetchHealth(): BackendHealth? = withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder()
                .url(serverUrl.trimEnd('/') + HEALTH_PATH)
                .get()
                .build()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "服务器地址不合法：$serverUrl" }
            return@withContext null
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Logger.w(TAG) { "健康检查返回 ${response.code}" }
                    return@withContext null
                }
                parseHealth(response.body?.string().orEmpty())
            }
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "健康检查失败" }
            null
        }
    }

    companion object {
        private const val TAG = "ApiClient"
        private const val HEALTH_PATH = "/health"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * 解析 `/health` 的响应。
         *
         * 字段缺了就当空字符串 —— 这是**尽力而为**的信息补充，
         * 解析失败绝不能影响会话本身（方案 §84）。
         */
        internal fun parseHealth(body: String): BackendHealth? = try {
            val root = json.parseToJsonElement(body) as? JsonObject ?: return null
            fun str(key: String) = root[key]?.jsonPrimitive?.contentOrNull.orEmpty()
            val degradations = root["degradations"]
                ?.let { element -> runCatching { element.jsonArray }.getOrNull() }
                // 只收**真正的字符串**。
                //
                // 这里不能用 `jsonPrimitive.contentOrNull` —— 那样 JSON 数字
                // 也会被转成字符串（`42` → `"42"`），而「42」当成降级文案
                // 显示给用户是没有意义的。数组里出现非字符串说明数据是坏的，
                // 跳过它比把它显示出来更诚实。
                ?.mapNotNull { item ->
                    (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                }
                .orEmpty()

            BackendHealth(
                asr = str("asr"),
                llm = str("llm"),
                tts = str("tts"),
                degradations = degradations,
            )
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "健康检查响应解析失败" }
            null
        }

        /** 超时全部显式设置，避免默认的无限等待把会话拖死（方案 §84）。 */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS) // 方案 §78：20~30s 心跳
            .retryOnConnectionFailure(true)
            .build()
    }
}
