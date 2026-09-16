package io.github.rockbenben.kidsai.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后端自述（`/health`）的解析。
 *
 * 这件事看着小，但它承担了一个具体的排查职责：
 * **后端默认跑的是 mock ASR**，会从固定台词里取句子 —— 孩子说什么，
 * 屏幕上都会出现「爸爸今天给我买了一个奥特曼」。
 *
 * 用户看到的是「识别完全不对」，而真正的原因在后端。
 * 客户端不主动去问，这个信息就永远传不过来。
 *
 * 所以这一层的原则是：**尽力而为，绝不因为解析失败影响会话**（方案 §84）。
 */
class ApiClientHealthTest {

    @Test
    fun `正常响应会解析出三个 provider 与降级项`() {
        val health = ApiClient.parseHealth(
            """
            {
              "ok": true,
              "asr": "mock",
              "llm": "mock",
              "tts": "mock",
              "wsPath": "/ws",
              "degradations": [
                "ASR 降级为 mock（AI 会答非所问，因为它听到的是固定台词）：自定义 ASR 需要设置 ASR_BASE_URL",
                "未加 --real，LLM/TTS 使用 mock（离线可跑，但不是真 AI）"
              ]
            }
            """.trimIndent(),
        )

        assertNotNull(health)
        assertEquals("mock", health!!.asr)
        assertEquals("mock", health.llm)
        assertEquals("mock", health.tts)
        assertEquals(2, health.degradations.size)
        assertTrue(health.degradations.first().contains("ASR"))
    }

    @Test
    fun `全部配好时降级项为空`() {
        val health = ApiClient.parseHealth(
            """{"ok":true,"asr":"openai-compat:whisper-1","llm":"deepseek:deepseek-chat","tts":"http","degradations":[]}""",
        )

        assertNotNull(health)
        assertTrue("配好时不该有降级项", health!!.degradations.isEmpty())
        assertEquals("openai-compat:whisper-1", health.asr)
    }

    @Test
    fun `缺字段不会崩，只是拿不到那部分信息`() {
        // 后端版本可能比客户端新/旧。字段缺了就当空，
        // 绝不能因为「多了或少了一个字段」把会话搞挂。
        val health = ApiClient.parseHealth("""{"ok":true}""")

        assertNotNull(health)
        assertEquals("", health!!.asr)
        assertTrue(health.degradations.isEmpty())
    }

    @Test
    fun `响应不是 JSON 时返回 null 而不是抛异常`() {
        assertNull(ApiClient.parseHealth("这不是 JSON"))
        assertNull(ApiClient.parseHealth(""))
        assertNull(ApiClient.parseHealth("<html>502 Bad Gateway</html>"))
    }

    @Test
    fun `顶层不是对象时返回 null`() {
        assertNull(ApiClient.parseHealth("[1,2,3]"))
        assertNull(ApiClient.parseHealth("\"just a string\""))
    }

    @Test
    fun `降级项里有非字符串元素时只跳过那一项`() {
        val health = ApiClient.parseHealth(
            """{"asr":"mock","degradations":["正常的一项", 42, null, "另一项"]}""",
        )

        assertNotNull(health)
        assertEquals(
            "非字符串项跳过，字符串项保留",
            listOf("正常的一项", "另一项"),
            health!!.degradations,
        )
    }

    @Test
    fun `未知字段被忽略`() {
        val health = ApiClient.parseHealth(
            """{"asr":"mock","futureField":{"nested":true},"degradations":[]}""",
        )

        assertNotNull("多了字段不该导致解析失败", health)
        assertEquals("mock", health!!.asr)
    }
}
