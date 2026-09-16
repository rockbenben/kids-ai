package io.github.rockbenben.kidsai.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音合成目录的完整性 + [TtsProviderSpec.voiceFor] 的三条规则。
 *
 * 与 [LlmProviderCatalogTest] 同源：这份目录是**数据**，数据出错不会有
 * 任何编译错误，只会让用户在设置页里选到一个填不出可用配置的供应商。
 */
class TtsProviderCatalogTest {

    @Test
    fun `供应商 id 不重复`() {
        val ids = TtsProviderCatalog.all.map { it.id }
        assertEquals("id 重复会让 byId 选到不确定的那一个", ids.size, ids.toSet().size)
    }

    @Test
    fun `每个供应商的 label 与默认模型都非空`() {
        for (spec in TtsProviderCatalog.all) {
            assertTrue("${spec.id} 的 label 是空的", spec.label.isNotBlank())
            assertTrue("${spec.id} 没有默认模型，请求会被服务端拒绝", spec.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `只有自建那一条允许没有默认地址`() {
        val withoutEndpoint = TtsProviderCatalog.all
            .filter { it.endpoint == null }
            .map { it.id }
            .toSet()

        assertEquals(
            "只有自建 / 本地那一条可以没有默认地址（它的地址因机器而异），实际是 $withoutEndpoint",
            setOf("custom"),
            withoutEndpoint,
        )
    }

    @Test
    fun `要密钥的供应商都给出去哪儿申请`() {
        for (spec in TtsProviderCatalog.all) {
            if (!spec.apiKeyOptional) {
                assertTrue(
                    "${spec.id} 需要密钥却没给 apiKeyUrl，用户不知道该去哪儿申请",
                    spec.apiKeyUrl.isNotBlank(),
                )
            }
        }
    }

    @Test
    fun `模型与音色选项的 label 与 value 都非空`() {
        for (spec in TtsProviderCatalog.all) {
            for (option in spec.models + spec.voices) {
                assertTrue("${spec.id} 有 label 为空的选项", option.label.isNotBlank())
                assertTrue("${spec.id} 有 value 为空的选项", option.value.isNotBlank())
            }
        }
    }

    @Test
    fun `默认模型在可选列表里 —— 否则下拉框会显示空白`() {
        for (spec in TtsProviderCatalog.all) {
            if (spec.models.isEmpty()) continue
            assertTrue(
                "${spec.id} 的默认模型 ${spec.defaultModel} 不在 models 列表里",
                spec.models.any { it.value == spec.defaultModel },
            )
        }
    }

    /**
     * 密钥按**供应商 id** 共用（见 [AsrProviderCatalog] 的说明）。
     *
     * 语音合成这一栏的文案是「选同一家的话密钥不用重复填」——
     * 如果某个 id 在 LLM 目录里根本不存在，那句话就是假的：
     * 用户选了它、在「AI 供应商」里找不到同一家，于是永远填不了密钥。
     */
    @Test
    fun `每个语音合成供应商的 id 都能在对话目录里找到 —— 否则「密钥共用」是假的`() {
        val llmIds = LlmProviderCatalog.all.map { it.id }.toSet()
        for (spec in TtsProviderCatalog.all) {
            assertTrue(
                "${spec.id} 在 LlmProviderCatalog 里没有同 id 的供应商，" +
                    "用户没法在那一栏填它的密钥",
                spec.id in llmIds,
            )
        }
    }

    @Test
    fun `未知 id 会退到默认供应商，而不是抛异常`() {
        // 用户从旧版本升上来时，设置里可能存着一个已经删掉的 id。
        assertEquals(TtsProviderCatalog.default.id, TtsProviderCatalog.byId("这个不存在").id)
        assertEquals(TtsProviderCatalog.default.id, TtsProviderCatalog.byId(null).id)
        assertEquals(TtsProviderCatalog.default.id, TtsProviderCatalog.byId("").id)
    }

    @Test
    fun `resolveId 把「不做语音合成的对话供应商」也归一化到本目录里`() {
        // 这是「语音合成默认跟随对话供应商」能成立的前提：
        // 对话供应商可能是 DeepSeek / Kimi，它们根本不提供语音合成。
        // 不归一化的话会构造出 providerId = "deepseek" 而 spec.id = "siliconflow"
        // 的自相矛盾状态，设置页的下拉显示会和实际用的东西对不上。
        assertEquals("siliconflow", TtsProviderCatalog.resolveId("deepseek"))
        assertEquals("siliconflow", TtsProviderCatalog.resolveId(null))
        assertEquals("openai", TtsProviderCatalog.resolveId("openai"))
        assertEquals("custom", TtsProviderCatalog.resolveId("custom"))
    }

    // -----------------------------------------------------------------------
    // voiceFor：三条规则
    // -----------------------------------------------------------------------

    @Test
    fun `没填音色时用默认音色`() {
        val spec = TtsProviderCatalog.byId("openai")
        assertEquals("marin", spec.voiceFor(spec.defaultModel, ""))
        assertEquals("marin", spec.voiceFor(spec.defaultModel, "   "))
    }

    @Test
    fun `带模型前缀的那家，目录里的音色只存裸名字`() {
        // 存完整形式（`模型名:音色名`）的话，用户一换模型，存下来的前缀
        // 就过期了 → 请求 400 → 悄悄降级成本机机械音，看不出原因。
        // 前缀统一由 voiceFor 在请求时按当前模型补。
        for (spec in TtsProviderCatalog.all) {
            if (!spec.voicePrefixedByModel) continue
            for (voice in listOf(spec.defaultVoice) + spec.voices.map { it.value }) {
                if (voice.isBlank()) continue
                assertFalse(
                    "${spec.id} 的音色「$voice」带了模型前缀 —— 换模型后它会过期",
                    voice.contains(':'),
                )
            }
        }
    }

    @Test
    fun `默认音色补上前缀之后就是服务端认识的形式`() {
        val siliconflow = TtsProviderCatalog.byId("siliconflow")
        assertEquals(
            "官方文档里的形式是 `模型名:音色名`",
            "FunAudioLLM/CosyVoice2-0.5B:alex",
            siliconflow.voiceFor(siliconflow.defaultModel, siliconflow.defaultVoice),
        )
    }

    @Test
    fun `不带模型前缀的那家原样发出去`() {
        val openai = TtsProviderCatalog.byId("openai")
        assertEquals("coral", openai.voiceFor("gpt-4o-mini-tts", "coral"))
        // 换模型不该动音色 —— OpenAI 的音色与模型无关。
        assertEquals("coral", openai.voiceFor("tts-1", "coral"))
    }

    @Test
    fun `带模型前缀的那家，前缀跟着当前模型走`() {
        val siliconflow = TtsProviderCatalog.byId("siliconflow")

        // 用户选了 CosyVoice2 的 alex，然后把模型换成 MOSS-TTSD。
        // 前缀不换的话请求会 400，而表现是「云端合成失败 → 悄悄降级成本机机械音」。
        assertEquals(
            "fnlp/MOSS-TTSD-v0.5:alex",
            siliconflow.voiceFor("fnlp/MOSS-TTSD-v0.5", "FunAudioLLM/CosyVoice2-0.5B:alex"),
        )
        // 没换模型时不该改动。
        assertEquals(
            "FunAudioLLM/CosyVoice2-0.5B:alex",
            siliconflow.voiceFor(
                "FunAudioLLM/CosyVoice2-0.5B",
                "FunAudioLLM/CosyVoice2-0.5B:alex",
            ),
        )
    }

    @Test
    fun `带模型前缀的那家，用户只填音色名时也能补上前缀`() {
        val siliconflow = TtsProviderCatalog.byId("siliconflow")
        assertEquals(
            "FunAudioLLM/CosyVoice2-0.5B:alex",
            siliconflow.voiceFor("FunAudioLLM/CosyVoice2-0.5B", "alex"),
        )
    }

    @Test
    fun `用户自己克隆的音色不加模型前缀`() {
        // SiliconFlow 的用户克隆音色长这样：`speech:名称:xxx:yyy`。
        // 给它套上模型前缀会变成一个不存在的音色。
        val siliconflow = TtsProviderCatalog.byId("siliconflow")
        val cloned = "speech:my-voice:cm04pf7az00061413w7kz5qxs:mjtkgbyuunvtybnsvbxd"

        assertEquals(cloned, siliconflow.voiceFor("fnlp/MOSS-TTSD-v0.5", cloned))
    }

    @Test
    fun `不需要音色的那家返回 null，而不是空串`() {
        // 返回空串的话，请求体里会多一个 `"voice": ""` ——
        // 在部分实现上那等于「用动态音色」，会得到完全不同的声音。
        val custom = TtsProviderCatalog.byId("custom")
        assertNull(custom.voiceFor(custom.defaultModel, ""))
        assertNull(custom.voiceFor(custom.defaultModel, "  "))
    }

    // -----------------------------------------------------------------------
    // 采样率：这两条是**从厂商文档核实来的事实**，不是我们的偏好
    // -----------------------------------------------------------------------

    @Test
    fun `SiliconFlow 支持指定采样率，而且要的是 16kHz`() {
        val spec = TtsProviderCatalog.byId("siliconflow")

        assertTrue(
            "官方文档里 wav/pcm 支持 8000/16000/24000/32000/44100 —— " +
                "能指定就要指定，否则默认 44100 要重采样",
            spec.supportsSampleRate,
        )
        assertEquals(
            "本项目的播放链路是 16kHz，请求它就不用重采样",
            16_000,
            spec.pcmSampleRateHz,
        )
    }

    @Test
    fun `OpenAI 没有采样率参数，pcm 固定 24kHz`() {
        val spec = TtsProviderCatalog.byId("openai")

        assertFalse(
            "OpenAI 的 createSpeech 没有 sample_rate 参数 —— " +
                "发过去会被当成未知字段",
            spec.supportsSampleRate,
        )
        assertEquals(
            "官方文档：pcm 是 raw samples in 24kHz, 16-bit signed, low-endian。 " +
                "按别的采样率解释它，声音会变调",
            24_000,
            spec.pcmSampleRateHz,
        )
    }

    @Test
    fun `目录里没有硬编码的密钥`() {
        // 红线守卫（方案 §45）：密钥不能被打进 APK。
        for (spec in TtsProviderCatalog.all) {
            val fields = listOf(
                spec.id, spec.label, spec.endpoint.orEmpty(),
                spec.defaultModel, spec.defaultVoice, spec.apiKeyUrl, spec.docs,
            )
            for (field in fields) {
                assertFalse(
                    "供应商数据里出现了疑似密钥的内容：${spec.id}",
                    SECRET_LIKE.containsMatchIn(field),
                )
            }
        }
    }

    @Test
    fun `没有把只支持英文的供应商放进来`() {
        // Groq 确实有 /openai/v1/audio/speech，但它的两个模型
        // （canopylabs/orpheus-v1-english / -arabic-saudi）只支持英语和阿拉伯语。
        // 这个 App 面向说中文的孩子，放进来只会让用户选完发现「AI 说不了中文」。
        assertFalse(
            "Groq 的语音合成不支持中文，不该出现在目录里",
            TtsProviderCatalog.all.any { it.id == "groq" },
        )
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
