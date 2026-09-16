package io.github.rockbenben.kidsai.vad

import io.github.rockbenben.kidsai.testutil.TestAudio
import io.github.rockbenben.kidsai.util.EngineException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/**
 * Silero VAD 的**真实推理**验证。
 *
 * 这是 Phase 2 里最有价值的一组测试：
 * 它用桌面版 onnxruntime 加载**同一个** `silero_vad.onnx`，
 * 对**真实语音**（Silero 官方 MIT 测试音频裁出的 4 秒）跑完整推理，
 * 因此不需要真机或模拟器就能确认模型接线是对的。
 *
 * 为什么必须有这组测试：
 * Silero VAD 的输入是 `context(64) + frame(512) = 576` 个采样，
 * 不是 512。少了前面那 64 个上下文采样，模型**不会报错**，
 * 而是对包括真实语音在内的一切输入都输出接近 0 的概率
 * （实测约 0.0005，看起来像「模型坏了」）。
 * 下面的 `真实语音会被判为人声` 就是在守住这一点。
 *
 * 参考值（Python + onnxruntime 对同一份夹具的实测结果）：
 * - 首秒静音：max 0.0262
 * - 后 3 秒语音：mean 0.9157，92.6% 的帧 > 0.5
 *
 * ## ⚠️ 为什么本机（Windows）会 skip 这几条
 *
 * onnxruntime 从 **1.21 起**的桌面版原生库需要**新版 MSVC 运行时**，
 * 而 1.20.0 的 Android 版原生库**不是 16 KB 对齐**（Google Play 自 2025-11-01 起
 * 强制要求，本项目 `targetSdk = 37`）—— 两个要求**只能同时满足在 1.22.0 上**：
 *
 * ```text
 * 版本      16KB 对齐（Play 硬要求）   桌面原生库在 Windows 能加载    telemetry
 * 1.20.0    ✗ 4096 B                  ✓                         无
 * 1.21.0    ✗ 4096 B                  ✗                         无
 * 1.22.0    ✓ 16384 B                 ✗ 缺 MSVC 运行时           无
 * ```
 *
 * 所以选了 **1.22.0**（Play 兼容是硬要求），代价是本机跑不了这组测试。
 * **但证据没有丢**：CI 跑在 Linux 上，那边能加载原生库 ——
 * 见下面的 `nativeMustWorkOnCi`：**CI 上不允许跳过**。
 */
class SileroVadModelTest {

    private val config = VadConfig()

    /**
     * 桌面版 onnxruntime 的原生库能不能加载。
     *
     * 单独探一次是为了给出**明确的跳过原因**，而不是让 4 条用例各报一个
     * `UnsatisfiedLinkError`（那种失败看起来像「模型接线错了」，而真相是环境缺 DLL）。
     */
    @Before
    fun skipWhenNativeUnavailable() {
        assumeTrue(
            "桌面版 onnxruntime 的原生库加载不了（Windows 缺新版 MSVC 运行时）——" +
                "这组测试在本机跑不了，CI（Linux）上会真跑。",
            nativeLoadable,
        )
    }

    private fun modelBytes(): ByteArray = TestAudio.resolve(
        "src/main/assets/silero_vad.onnx",
        "app/src/main/assets/silero_vad.onnx",
    ).readBytes()

    private fun speechFrames(): List<ByteArray> {
        val wav = TestAudio.readPcm16Wav(
            TestAudio.resolve(
                "src/test/resources/audio/speech_16k_mono.wav",
                "app/src/test/resources/audio/speech_16k_mono.wav",
            ),
        )
        assertEquals("夹具必须是 16kHz", 16_000, wav.sampleRateHz)
        return TestAudio.slice(wav.pcm, config.frameBytes)
    }

    private fun <T> withModel(block: (SileroVadModel) -> T): T =
        SileroVadModel(modelBytes(), config).use(block)

    // -----------------------------------------------------------------------
    // 加载与契约
    // -----------------------------------------------------------------------

    @Test
    fun `模型可以加载且帧长符合约定`() {
        withModel { model ->
            assertEquals(1024, model.frameBytes)
            assertEquals(512, model.config.frameSamples)
            assertEquals(64, model.config.contextSamples)
        }
    }

    @Test
    fun `帧长不对时会抛出可恢复异常而不是崩溃`() {
        withModel { model ->
            assertThrows(EngineException::class.java) {
                model.process(ByteArray(512)) // 只有半个帧
            }
        }
    }

    @Test
    fun `空模型字节会被拒绝`() {
        assertThrows(EngineException::class.java) {
            SileroVadModel(ByteArray(0), config)
        }
    }

    // -----------------------------------------------------------------------
    // 静音
    // -----------------------------------------------------------------------

    @Test
    fun `纯静音的概率始终很低`() {
        withModel { model ->
            val probabilities = (0 until 60).map {
                model.process(ByteArray(config.frameBytes)).confidence
            }

            assertTrue(
                "静音的最大概率 = ${probabilities.max()}，应远低于 0.5",
                probabilities.max() < 0.1f,
            )
            assertTrue(
                "静音不应被判为人声",
                probabilities.none { it >= config.speechThreshold },
            )
        }
    }

    @Test
    fun `确定性伪噪声不会被判成人声`() {
        withModel { model ->
            var state = 12_345
            val frame = ByteArray(config.frameBytes)
            for (index in 0 until config.frameSamples) {
                state = state * 1_103_515_245 + 12_345
                val raw = ((state ushr 16) and 0x7FFF) - 16_384
                // 约 -20dB 的白噪声
                val sample = (raw.toLong() * 3_000L / 16_384L).toInt().toShort()
                frame[index * 2] = (sample.toInt() and 0xFF).toByte()
                frame[index * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
            }

            val probabilities = (0 until 30).map { model.process(frame).confidence }

            assertTrue(
                "噪声的最大概率 = ${probabilities.max()}，应低于阈值",
                probabilities.max() < config.speechThreshold,
            )
        }
    }

    // -----------------------------------------------------------------------
    // 真实语音（关键）
    // -----------------------------------------------------------------------

    @Test
    fun `真实语音会被判为人声`() {
        val frames = speechFrames()
        assertTrue("夹具应有足够的帧，实际 ${frames.size}", frames.size >= 120)

        withModel { model ->
            val probabilities = frames.map { model.process(it).confidence }

            // 夹具的前 1 秒是静音（31 帧）
            val leadingSilenceMax = probabilities.take(30).max()
            assertTrue(
                "前 1 秒应为静音，实际最大概率 = $leadingSilenceMax",
                leadingSilenceMax < 0.1f,
            )

            // 之后 3 秒是持续语音
            val speechRegion = probabilities.drop(40)
            val mean = speechRegion.average().toFloat()
            val speechRatio = speechRegion.count { it > config.speechThreshold }.toFloat() /
                speechRegion.size

            assertTrue("语音段平均概率 = $mean，应 > 0.7", mean > 0.7f)
            assertTrue("语音段判为人声的比例 = $speechRatio，应 > 0.8", speechRatio > 0.8f)
        }
    }

    @Test
    fun `语音段与静音段的判定差异必须非常明显`() {
        val frames = speechFrames()

        withModel { model ->
            val probabilities = frames.map { model.process(it).confidence }
            val silenceMean = probabilities.take(30).average().toFloat()
            val speechMean = probabilities.drop(40).average().toFloat()

            assertTrue(
                "静音 mean=$silenceMean 语音 mean=$speechMean，差距应大于 0.6",
                speechMean - silenceMean > 0.6f,
            )
        }
    }

    // -----------------------------------------------------------------------
    // 状态
    // -----------------------------------------------------------------------

    @Test
    fun `reset 之后回到完全相同的冷启动结果`() {
        val frames = speechFrames()

        withModel { model ->
            val cold = model.process(frames[0]).confidence

            // 先跑一段，让 LSTM 状态与 context 都发生变化
            frames.take(30).forEach { model.process(it) }

            model.reset()
            val coldAgain = model.process(frames[0]).confidence

            assertEquals("reset 应把状态与上下文都清空", cold, coldAgain, 1e-6f)
        }
    }

    @Test
    fun `同样的输入序列两次运行结果一致`() {
        val frames = speechFrames().take(40)

        val first = withModel { model -> frames.map { model.process(it).confidence } }
        val second = withModel { model -> frames.map { model.process(it).confidence } }

        assertEquals(first.size, second.size)
        first.indices.forEach { index ->
            assertEquals("第 $index 帧", first[index], second[index], 1e-6f)
        }
    }

    @Test
    fun `状态会在帧之间传递而不是每帧独立`() {
        val frames = speechFrames()

        withModel { model ->
            // 冷启动处理第 60 帧
            val cold = model.process(frames[60]).confidence

            // 重置后先喂 60 帧，再处理同一帧，此时状态已经完全不同
            model.reset()
            frames.take(60).forEach { model.process(it) }
            val warm = model.process(frames[60]).confidence

            assertTrue(
                "冷启动=$cold 热状态=$warm，两者应明显不同（说明状态确实在传递）",
                kotlin.math.abs(cold - warm) > 0.05f,
            )
        }
    }

    companion object {
        /** 见类注释里那张表：1.22.0 的桌面原生库在 Windows 上要新版 MSVC 运行时。 */
        private val nativeLoadable: Boolean = runCatching {
            ai.onnxruntime.OrtEnvironment.getEnvironment()
            true
        }.getOrElse { false }

        /**
         * ⚠️ **CI 上不许跳过。**
         *
         * 这组测试的全部意义就是「真跑一次模型推理」——
         * 静默跳过等于把证据换成一句「没跑」，而这个项目最怕的就是那种
         * 「看起来绿、其实什么都没验」的状态。所以 CI 上加载不了就直接红。
         */
        @BeforeClass
        @JvmStatic
        fun nativeMustWorkOnCi() {
            if (!nativeLoadable && System.getenv("CI") != null) {
                fail(
                    "CI 上桌面版 onnxruntime 加载不了 —— 这组测试在 CI 上必须真跑，" +
                        "不能跳过。检查 CI 环境的运行时依赖。",
                )
            }
        }
    }
}
