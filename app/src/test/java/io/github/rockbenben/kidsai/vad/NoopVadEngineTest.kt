package io.github.rockbenben.kidsai.vad

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 占位 VAD 的行为约定。
 *
 * 它必须**永远**返回「没有人声」，这样：
 * - 音频链路可以安全地跑通，不会因为一个假 VAD 触发误回复；
 * - 换成真实 VAD（silero / energy）时，行为差异一目了然。
 */
class NoopVadEngineTest {

    private val engine = NoopVadEngine()

    @Test
    fun `实现名固定`() {
        assertEquals("noop", engine.name)
    }

    @Test
    fun `任何输入都返回静音`() {
        val result = engine.process(ByteArray(640))

        assertFalse(result.speech)
        assertEquals(0f, result.confidence, 0f)
    }

    @Test
    fun `空输入也不会崩`() {
        assertFalse(engine.process(ByteArray(0)).speech)
    }

    @Test
    fun `reset 不会改变行为`() {
        engine.reset()

        assertFalse(engine.process(ByteArray(640)).speech)
    }
}
