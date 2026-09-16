package io.github.rockbenben.kidsai.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「什么都没配」时那句话。
 *
 * ## 为什么一句话也值得一条测试
 *
 * 因为**它曾经说反了**：
 * ```text
 * 还没配置 AI —— …两者都没有的话，语音识别和 AI 回复都不可用
 * ```
 * 而语音识别一直是可用的 —— 默认那条路是本机识别，不需要密钥也不需要地址
 * （行为由 `AsrRoutingTest > 默认选中的就是本机识别` 与
 *   `选了本机时密钥无关紧要` 钉住）。
 *
 * 于是每个新用户第一次打开就看到一句「识别不可用」，而它明明能用 ——
 * 他会以为 App 坏了，甚至不会去试。
 *
 * **它当初写错的原因很典型：这句话描述的是别处的行为**（ASR 路由、TTS 降级），
 * 而那两处后来都改过（本机识别成了默认、云端 TTS 失败会降级到本机），
 * 文案没人回来跟着改。
 *
 * 所以这里守的是**说法**，而路由那两条守的是**行为**。两者都要有：
 * 只有行为测试的话，文案可以说反；只有文案测试的话，行为可能变而文案不变。
 */
class NothingConfiguredMessageTest {

    private val message = nothingConfiguredMessage()

    @Test
    fun `要说清后果是「AI 不会回复」，而不是笼统的「不可用」`() {
        // 「不可用」这三个字太模糊：用户分不清是 AI 不可用、识别不可用，还是全都不可用。
        assertTrue("要说清到底什么不可用：$message", message.contains("AI 不会回复"))
    }

    @Test
    fun `要告诉用户识别与合成不受影响 —— 它们本来就与这里无关`() {
        // ⚠️ 这一条就是当初说反的地方。
        //
        // 语音识别走的是「用户在设置里选的那条路」，默认是本机识别 ——
        // 它不需要任何密钥、任何地址，所以「没配 AI」这件事与它无关。
        // 语音合成同理：默认「自动」，云端配不上时降级到系统语音。
        assertTrue("要提到语音识别：$message", message.contains("语音识别"))
        assertTrue("要提到语音合成：$message", message.contains("语音合成"))
        assertTrue("要说清它们不受影响：$message", message.contains("不受这里影响"))
    }

    @Test
    fun `不能再说「语音识别…不可用」`() {
        // 原文是「语音识别和 AI 回复都不可用」。这一条是**反面断言**，
        // 防的是有人把旧文案改回来 —— 旧文案看起来更简短、更顺口。
        assertFalse(
            "识别是可用的，不能这么说：$message",
            message.contains("语音识别和 AI 回复都不可用"),
        )
        assertFalse(
            "也不能把「不可用」笼统地套在识别上：$message",
            message.contains("语音识别不可用"),
        )
    }

    @Test
    fun `要给出两条出路 —— 只说「没配」等于把用户晾在那儿`() {
        assertTrue("要说清怎么配：$message", message.contains("API Key"))
        // ⚠️ 断言**界面上那一栏的确切名字**，而不是「提到了后端」。
        //
        // 原来这里断言的是 `contains("Backend")` —— 文案里写着「自建 Backend 的地址」，
        // 而设置页那一栏叫**「自建后端地址」**。用户照着横幅去设置里找一个
        // 叫「自建 Backend」的地方，是找不到的。
        // 出路要**指到具体那一栏**，所以断言也该钉在那一栏的名字上。
        assertTrue(
            "要给出另一条路，而且用界面上那一栏的名字：$message",
            message.contains("自建后端地址"),
        )
    }
}
