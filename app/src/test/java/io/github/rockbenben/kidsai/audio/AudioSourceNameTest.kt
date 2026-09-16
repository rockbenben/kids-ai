package io.github.rockbenben.kidsai.audio

import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 音源名（调试面板与诊断报告里那一行）。
 *
 * ## 为什么这件小事值得单独一条测试
 *
 * `AudioRecord` 在 JVM 上构造不了，所以「这台设备上到底用了哪个音源」
 * 这件事**只能在真机上观察**。而观察的唯一入口就是这一行字符串 ——
 * 它错一个字，用户贴回来的诊断就没法解读。
 *
 * 常量的值是编译期内联的，所以这个测试不需要 Robolectric。
 */
class AudioSourceNameTest {

    @Test
    fun `三个音源各报各的名字`() {
        assertEquals(
            "VOICE_COMMUNICATION",
            describeSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION),
        )
        assertEquals(
            "VOICE_RECOGNITION",
            describeSource(MediaRecorder.AudioSource.VOICE_RECOGNITION),
        )
        assertEquals("MIC", describeSource(MediaRecorder.AudioSource.MIC))
    }

    @Test
    fun `不认识的音源报出数字，而不是假装认识`() {
        // 悄悄回落到某个已知名字的话，诊断报告会说谎 ——
        // 而这份报告是排查设备差异的唯一依据。
        assertEquals("source#9999", describeSource(9999))
    }
}
