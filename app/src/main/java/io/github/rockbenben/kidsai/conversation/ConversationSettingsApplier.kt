package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChildProfile
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.tts.TtsConfig
import io.github.rockbenben.kidsai.tts.TtsEngineMode
import io.github.rockbenben.kidsai.turn.TurnConfig

/**
 * 把用户设置翻译成引擎配置（方案 §70 / §71）。
 *
 * 单独抽成一个纯函数，是因为这里最容易出**「改了没用」**的问题：
 * 设置页写好了、DataStore 存对了，但值没有真的走到引擎里。
 * 纯函数可以脱离 Android 单测，所以「哪个设置影响哪个配置」这件事能被钉住。
 *
 * 映射关系：
 * ```text
 * waitTimeoutMs    → TurnConfig.baseSilenceTimeoutMs   孩子说完之后等多久
 * speechRate       → TtsConfig.speechRate              语速
 * voiceId          → TtsConfig.voiceId                 音色
 * ttsEngineMode    → TtsConfig.mode                    用哪种语音
 * childAgeGroup    → 系统 Prompt 里的孩子画像
 * responseLength   → 系统 Prompt 里的长度偏好
 * saveHistory      → 是否把对话写进历史
 * ```
 */
object ConversationSettingsApplier {

    /**
     * 应用等待时长。
     *
     * 注意 `maxContinuationWaitMs` 也要跟着放大：它是不管语义判断如何、
     * 最多等多久的兜底。如果用户把等待调到 3 秒，而兜底还是 4 秒，
     * 自适应等待就几乎没有发挥空间了。
     */
    fun applyToTurnConfig(base: TurnConfig, settings: AppSettings): TurnConfig {
        val wait = settings.waitTimeoutMs.coerceIn(
            TurnConfig.MIN_BASE_SILENCE_TIMEOUT_MS,
            TurnConfig.MAX_BASE_SILENCE_TIMEOUT_MS,
        )
        return base.copy(
            baseSilenceTimeoutMs = wait,
            // 兜底至少比基础等待多留一半余量，否则自适应等待没意义
            maxContinuationWaitMs = maxOf(base.maxContinuationWaitMs, wait * 2),
        )
    }

    /** 应用语速与音色。 */
    fun applyToTtsConfig(base: TtsConfig, settings: AppSettings): TtsConfig {
        val rate = settings.speechRate.coerceIn(
            TtsConfig.MIN_SPEECH_RATE,
            TtsConfig.MAX_SPEECH_RATE,
        )
        return base.copy(
            speechRate = rate,
            // ⚠️ 这里传的是**原始值**（可能为 null），而不是
            // `toTtsProviderSelection().voice` —— 后者会把目录里的默认音色
            // （比如 SiliconFlow 的 `alex`）也填进来，于是：
            //   · 走自建后端时，后端会收到一个它不认识的音色名；
            //   · 本机 TTS 也会收到一个不属于它的名字。
            // 「没选过就用该 Provider 自己的默认音色」这件事，由真正知道
            // 自己是哪家的那个 Provider 决定（见 DirectOpenAiTtsProvider）。
            voiceId = settings.voiceId,
            mode = settings.ttsEngineMode,
            // 「只用本机」时不该再尝试远端；反过来也一样。
            // 这一条不写的话，设置看起来生效了，实际远端还在被尝试。
            localFallbackEnabled = settings.ttsEngineMode != TtsEngineMode.REMOTE_ONLY,
        )
    }

    /**
     * 孩子画像，进系统 Prompt（方案 §28 / §32）。
     *
     * 只从**枚举**年龄段推导，不让用户填自由文本 ——
     * 自由文本会变成「提示词注入」的入口，而这个产品的用户是孩子。
     */
    fun childProfile(settings: AppSettings): ChildProfile =
        ChildProfile(ageGroup = settings.childAgeGroup)
}
