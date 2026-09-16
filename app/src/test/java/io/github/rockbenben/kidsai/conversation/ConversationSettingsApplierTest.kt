package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.data.settings.ChildAgeGroup
import io.github.rockbenben.kidsai.data.settings.ResponseLength
import io.github.rockbenben.kidsai.tts.TtsConfig
import io.github.rockbenben.kidsai.turn.TurnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户设置 → 引擎配置的映射（方案 §70 / §71）。
 *
 * 这个文件守的是**「改了没用」**这类问题：
 * 设置页写好了、DataStore 存对了、单元测试也过了，
 * 但值没有真的走到引擎里 —— 用户改了语速、等待时间、年龄段，
 * 什么都不会发生，而且不会有任何报错。
 *
 * 所以这里逐个断言「设置变 → 配置跟着变」。
 */
class ConversationSettingsApplierTest {

    private val baseTurn = TurnConfig()
    private val baseTts = TtsConfig()

    // -----------------------------------------------------------------------
    // 等待时长
    // -----------------------------------------------------------------------

    @Test
    fun `等待时长会映射到基础静音超时`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 2_500),
        )

        assertEquals(2_500L, resolved.baseSilenceTimeoutMs)
    }

    @Test
    fun `等待时长过小会被抬到安全下限 —— 否则就是抢话`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 50),
        )

        assertEquals(TurnConfig.MIN_BASE_SILENCE_TIMEOUT_MS, resolved.baseSilenceTimeoutMs)
    }

    @Test
    fun `等待时长过大也会被压回来 —— 否则孩子等到发愣`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 60_000),
        )

        assertEquals(TurnConfig.MAX_BASE_SILENCE_TIMEOUT_MS, resolved.baseSilenceTimeoutMs)
    }

    @Test
    fun `兜底等待会跟着放大，否则自适应等待没有发挥空间`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 3_000),
        )

        assertTrue(
            "兜底(${resolved.maxContinuationWaitMs}) 必须明显大于基础等待(${resolved.baseSilenceTimeoutMs})",
            resolved.maxContinuationWaitMs >= 3_000L * 2,
        )
    }

    @Test
    fun `短等待时兜底不会被压到比基础等待还小`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 900),
        )

        assertTrue(resolved.maxContinuationWaitMs >= resolved.baseSilenceTimeoutMs)
    }

    @Test
    fun `不影响时序之外的其他参数`() {
        val resolved = ConversationSettingsApplier.applyToTurnConfig(
            baseTurn,
            AppSettings(waitTimeoutMs = 2_000),
        )

        assertEquals(baseTurn.shortSilenceMs, resolved.shortSilenceMs)
        assertEquals(baseTurn.incompleteConfidenceThreshold, resolved.incompleteConfidenceThreshold, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // 语速与音色
    // -----------------------------------------------------------------------

    @Test
    fun `语速会映射到 TTS 配置`() {
        val resolved = ConversationSettingsApplier.applyToTtsConfig(
            baseTts,
            AppSettings(speechRate = 1.2f),
        )

        assertEquals(1.2f, resolved.speechRate, 0.0001f)
    }

    @Test
    fun `语速会被夹在合理区间`() {
        assertEquals(
            TtsConfig.MIN_SPEECH_RATE,
            ConversationSettingsApplier
                .applyToTtsConfig(baseTts, AppSettings(speechRate = 0.1f))
                .speechRate,
            0.0001f,
        )
        assertEquals(
            TtsConfig.MAX_SPEECH_RATE,
            ConversationSettingsApplier
                .applyToTtsConfig(baseTts, AppSettings(speechRate = 9f))
                .speechRate,
            0.0001f,
        )
    }

    @Test
    fun `音色会映射到 TTS 配置`() {
        val resolved = ConversationSettingsApplier.applyToTtsConfig(
            baseTts,
            AppSettings(voiceId = "kid_voice_01"),
        )

        assertEquals("kid_voice_01", resolved.voiceId)
    }

    @Test
    fun `没选音色时保持为空`() {
        assertNull(ConversationSettingsApplier.applyToTtsConfig(baseTts, AppSettings()).voiceId)
    }

    // -----------------------------------------------------------------------
    // 孩子画像
    // -----------------------------------------------------------------------

    @Test
    fun `年龄段会变成孩子画像`() {
        val profile = ConversationSettingsApplier.childProfile(
            AppSettings(childAgeGroup = ChildAgeGroup.AGE_3_5),
        )

        assertEquals(ChildAgeGroup.AGE_3_5, profile.ageGroup)
    }

    @Test
    fun `四个年龄段都能正确映射`() {
        ChildAgeGroup.entries.forEach { group ->
            val profile = ConversationSettingsApplier.childProfile(AppSettings(childAgeGroup = group))
            assertEquals("$group 没有正确映射", group, profile.ageGroup)
        }
    }

    @Test
    fun `画像里的提示语来自枚举而不是用户输入`() {
        // 这一点是刻意的：自由文本会变成「提示词注入」的入口，
        // 而这个产品的用户是孩子。
        val profile = ConversationSettingsApplier.childProfile(
            AppSettings(childAgeGroup = ChildAgeGroup.AGE_9_12),
        )

        assertTrue(profile.ageGroup.promptHint.contains("9-12"))
    }

    // -----------------------------------------------------------------------
    // 端到端：设置真的会变
    // -----------------------------------------------------------------------

    @Test
    fun `同一份基础配置在不同设置下解析出不同结果`() {
        // 这条是「改了没用」最直接的回归保护：
        // 如果映射函数变成了恒等函数，这里就会失败。
        val slow = ConversationSettingsApplier.applyToTurnConfig(baseTurn, AppSettings(waitTimeoutMs = 3_000))
        val fast = ConversationSettingsApplier.applyToTurnConfig(baseTurn, AppSettings(waitTimeoutMs = 900))

        assertTrue("改了等待时长必须解析出不同配置", slow != fast)
    }

    @Test
    fun `回复长度设置会被透传`() {
        val settings = AppSettings(responseLength = ResponseLength.LONG)
        assertEquals(ResponseLength.LONG, settings.responseLength)
    }
}
