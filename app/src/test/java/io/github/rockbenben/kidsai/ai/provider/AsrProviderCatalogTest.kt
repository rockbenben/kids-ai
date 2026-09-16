package io.github.rockbenben.kidsai.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音识别目录的完整性，以及**两条从厂商文档核实来的事实**。
 *
 * 与 [LlmProviderCatalogTest] 同源：这份目录是**数据**，数据出错不会有任何
 * 编译错误，只会让用户选到一个填不出可用配置的供应商 ——
 * 或者更糟：选到一个**厂商根本不提供**的模型名，然后每次识别都失败。
 */
class AsrProviderCatalogTest {

    @Test
    fun `供应商 id 不重复`() {
        val ids = AsrProviderCatalog.all.map { it.id }
        assertEquals("id 重复会让 byId 选到不确定的那一个", ids.size, ids.toSet().size)
    }

    @Test
    fun `每个供应商的 label 与默认模型都非空`() {
        for (spec in AsrProviderCatalog.all) {
            assertTrue("${spec.id} 的 label 是空的", spec.label.isNotBlank())
            assertTrue("${spec.id} 没有默认模型，请求会被服务端拒绝", spec.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `只有本机识别与自建那两条允许没有默认地址`() {
        val withoutEndpoint = AsrProviderCatalog.all
            .filter { it.endpoint == null }
            .map { it.id }
            .toSet()

        assertEquals(
            "只有「本机识别」与「自建 Whisper」可以没有默认地址（它们不走云端）",
            setOf(AsrProviderCatalog.ON_DEVICE_ID, "custom"),
            withoutEndpoint,
        )
    }

    @Test
    fun `要密钥的供应商都给出去哪儿申请`() {
        for (spec in AsrProviderCatalog.all) {
            if (!spec.apiKeyOptional) {
                assertTrue(
                    "${spec.id} 需要密钥却没给 apiKeyUrl，用户不知道该去哪儿申请",
                    spec.apiKeyUrl.isNotBlank(),
                )
            }
        }
    }

    @Test
    fun `默认模型在可选列表里 —— 否则下拉框会显示空白`() {
        for (spec in AsrProviderCatalog.all) {
            if (spec.models.isEmpty()) continue
            assertTrue(
                "${spec.id} 的默认模型 ${spec.defaultModel} 不在 models 列表里",
                spec.models.any { it.value == spec.defaultModel },
            )
        }
    }

    @Test
    fun `模型选项的 label 与 value 都非空`() {
        for (spec in AsrProviderCatalog.all) {
            for (model in spec.models) {
                assertTrue("${spec.id} 有 label 为空的模型选项", model.label.isNotBlank())
                assertTrue("${spec.id} 有 value 为空的模型选项", model.value.isNotBlank())
            }
        }
    }

    @Test
    fun `未知 id 会退到默认供应商，而不是抛异常`() {
        assertEquals(AsrProviderCatalog.default.id, AsrProviderCatalog.byId("这个不存在").id)
        assertEquals(AsrProviderCatalog.default.id, AsrProviderCatalog.byId(null).id)
        assertEquals(AsrProviderCatalog.default.id, AsrProviderCatalog.byId("").id)
    }

    @Test
    fun `默认是本机识别 —— 「本机优先」这个产品决策靠它表达`() {
        assertEquals(AsrProviderCatalog.ON_DEVICE_ID, AsrProviderCatalog.default.id)
    }

    // -----------------------------------------------------------------------
    // 从厂商文档核实来的事实（2026-09-18）
    //
    // 这两条**不是我们的偏好**，是核对官方文档之后钉下来的约束。
    // 它们变了的话，改这里之前先去把文档再看一遍。
    // -----------------------------------------------------------------------

    @Test
    fun `SiliconFlow 不列它根本不提供的模型`() {
        // ⚠️ 这条是补一个真 bug：目录里原来给 SiliconFlow 列着 `whisper-large-v3`，
        // 而它的转写只提供 SenseVoiceSmall 与 TeleSpeechASR。
        // 选到那个名字的用户只会看到「一次都没识别出内容」——
        // 而看不出原因是模型名不存在（服务端返回 404/400，日志里只有一行）。
        val siliconflow = AsrProviderCatalog.byId("siliconflow")
        val models = siliconflow.models.map { it.value }

        assertFalse(
            "SiliconFlow 不提供 whisper 系列 —— 列上去等于让用户选一个必然失败的模型：$models",
            models.any { it.contains("whisper", ignoreCase = true) },
        )
        assertTrue(
            "它文档里的两个模型都要在列表里：$models",
            models.containsAll(listOf("FunAudioLLM/SenseVoiceSmall", "TeleAI/TeleSpeechASR")),
        )
    }

    @Test
    fun `只有文档里声明了 language 的那几家才发这个参数`() {
        // 2026-09-18 核对文档：
        //   OpenAI      有 language ✓
        //   Groq        有 language ✓（Optional，ISO-639-1）
        //   SiliconFlow **只文档化了 file 与 model** ✗
        //
        // 给没声明的接口发未声明字段，最坏情况是 400 ——
        // 而表现是每一次识别都失败，与「麦克风坏了」「模型名不对」长得一样。
        assertFalse(
            "SiliconFlow 的转写接口没有文档化 language",
            AsrProviderCatalog.byId("siliconflow").supportsLanguageParam,
        )
        assertTrue(AsrProviderCatalog.byId("groq").supportsLanguageParam)
        assertTrue(AsrProviderCatalog.byId("openai").supportsLanguageParam)
    }

    @Test
    fun `目录里没有硬编码的密钥`() {
        // 红线守卫（方案 §45）：密钥不能被打进 APK。
        for (spec in AsrProviderCatalog.all) {
            val fields = listOf(
                spec.id, spec.label, spec.endpoint.orEmpty(),
                spec.defaultModel, spec.apiKeyUrl, spec.docs,
            )
            for (field in fields) {
                assertFalse(
                    "供应商数据里出现了疑似密钥的内容：${spec.id}",
                    SECRET_LIKE.containsMatchIn(field),
                )
            }
        }
    }

    private companion object {
        /**
         * 疑似密钥的形态。
         *
         * ⚠️ **不能**简单写 `field.contains("sk-")` —— 那会误报：
         * `vosk-model-small-cn-0.22` 里就含 `sk-`（vo**sk-**model）。
         * 这个项目里已经有 44MB 的 Vosk 模型名走这条断言。
         *
         * 判据是「`sk-` 出现在一个词的**开头**，而且后面跟着一长串
         * 密钥字符」—— 真实的密钥是 `sk-proj-xxxxx` / `sk-xxxxx` 这种。
         */
        val SECRET_LIKE = Regex("""(^|[^A-Za-z])sk-[A-Za-z0-9_-]{16,}""")
    }
}
