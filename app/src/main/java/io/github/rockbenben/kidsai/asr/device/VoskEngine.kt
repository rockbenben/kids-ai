package io.github.rockbenben.kidsai.asr.device

import org.vosk.Model
import org.vosk.Recognizer

/**
 * Vosk 识别器的**薄封装**。
 *
 * ## 为什么要有这一层
 *
 * `org.vosk.Recognizer` 是 JNI 包装，构造它会加载原生库 ——
 * 在 JVM 单元测试里必然失败（`UnsatisfiedLinkError`）。
 * 于是 [VoskAsrProvider] 里那些**时序逻辑**（复位、限流、过期结果丢弃、
 * 最终结果什么时候推出去）以前一行都测不到，只能靠真机。
 *
 * 而真机刚给过一次教训：端侧识别一个字都没有。那次根因在别处（模型路径），
 * 但它暴露了「只能靠真机验证」这条路的代价 —— **出了问题时没法用测试
 * 把范围缩小**，只能靠猜。所以这里开一个缝，把原生调用收进这个接口。
 *
 * 接口刻意做得**很窄**（五个方法、全是同步、没有协程）：
 * 它只是原生的转发，任何逻辑都不该住在这里。逻辑住在 provider 里，
 * 那里才是需要被测的地方。
 */
interface VoskEngine {

    /**
     * 喂一段 PCM。
     *
     * 返回值（Vosk 用它表示「我认为一句话结束了」）**被刻意丢弃** ——
     * 断句由本项目的 TurnDetector 决定（方案 §2.1）。
     */
    fun acceptWaveForm(audio: ByteArray, length: Int)

    /** 中间结果，形如 `{"partial" : "爸爸今天"}`。 */
    fun partialResult(): String

    /** 最终结果，形如 `{"text" : "爸爸今天给我买了一个奥特曼"}`。 */
    fun finalResult(): String

    /** 复位到「一句话的开始」。 */
    fun reset()

    fun close()
}

/**
 * 真实实现：创建并持有 Vosk 的 [Model] 与 [Recognizer]，把调用原样转发。
 *
 * ## 为什么创建与配置都在这里，而不是在装配点
 *
 * 下面 `init` 里的两行都是**必须做对**的事，而它们只影响这个原生对象的行为。
 * 放在装配点（`AppContainer` 的 lambda 里）的话，没有任何测试能碰到它们 ——
 * 漏了也不报错，只是行为悄悄不对：
 *
 * ```text
 * 漏了 setEndpointerMode(VERY_LONG)  → Vosk 自己断句，把孩子的半句切掉
 * 漏了 setWords(true)               → 最终结果里没有 result 数组，
 *                                     置信度恒为「未知」（面板显示 -）
 * ```
 *
 * 收进这里，至少让「原生对象」和「它的配置」在一起，读代码的人一眼能看全。
 *
 * ⚠️ 诚实地说：这两条**仍然没有自动化测试** —— 构造 [Recognizer] 需要原生库，
 * JVM 上必然失败。所以每一条都在注释里写清了「不这么做会怎样」，
 * 并且**只在这一个地方**做，避免出现「两处各配一半」。
 */
class RealVoskEngine(modelDir: String, sampleRateHz: Int) : VoskEngine {

    private val recognizer = Recognizer(Model(modelDir), sampleRateHz.toFloat()).apply {
        // 让它尽量别自己断句 —— 断句是我们的 TurnDetector 的事。
        // 孩子的节奏是「说一半 → 停一下 → 接着说」，默认断句会把中间那段切掉。
        setEndpointerMode(Recognizer.EndpointerMode.VERY_LONG)

        // Vosk 默认 words = false，那种情况下 finalResult 只有 `{"text": "..."}`，
        // 没有 result 数组 —— 而 averageConfidence 正是靠它算真实置信度的。
        // （读 AAR 确认过：构造函数里没有任何 setWords 调用，走的是原生默认值。）
        setWords(true)
    }

    override fun acceptWaveForm(audio: ByteArray, length: Int) {
        recognizer.acceptWaveForm(audio, length)
    }

    override fun partialResult(): String = recognizer.partialResult

    override fun finalResult(): String = recognizer.finalResult

    override fun reset() = recognizer.reset()

    override fun close() = recognizer.close()
}
