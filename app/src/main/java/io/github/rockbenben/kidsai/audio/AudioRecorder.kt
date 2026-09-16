package io.github.rockbenben.kidsai.audio

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * 麦克风采集抽象（方案 §13）。
 *
 * 关键约定：
 * - 只负责把 PCM 变成 20~40ms 的小块推出去，**不做任何判断**。
 * - 不知道 VAD、ASR、TurnDetector 的存在。
 * - 生命周期由 ConversationEngine / ForegroundService 持有，**绝不交给 Activity**
 *   （方案 §94.9）。Activity 重建、屏幕旋转都不应该影响采集。
 */
interface AudioRecorder {

    /** 本采集器输出的格式。第一版固定 PCM / 16-bit / mono / 16 kHz。 */
    val format: AudioFormat

    /**
     * **实际**每一块音频的时长（毫秒）。方案 §13 要求落在 20~40ms。
     *
     * ## 为什么它是接口上的一员，而不是某个配置里的一个数
     *
     * 调试面板与降级横幅都要把「丢了 N 块」换算成「约 M 毫秒」——
     * 那个换算只有乘对**这个采集器真实用的块长**才有意义。
     *
     * ⚠️ 这条线原来是错的，而且是**三份表述**：
     * ```text
     * AudioRecordRecorder.DEFAULT_CHUNK_MS = 20   ← 真正生效的那个
     * ConversationConfig.audioChunkMs      = 20   ← 只被显示读（看着像流水线参数，其实不是）
     * ConversationEngineImpl.AUDIO_CHUNK_MS = 20  ← 只被横幅读
     * ```
     * 三个数谁都不从谁那儿推。构造 `AudioRecordRecorder(chunkDurationMs = 40)`
     * 之后，界面上仍然写着「20ms/块」、横幅仍然按 20 算 ——
     * **用户看到的数字是假的**，而没有任何测试会红（每一处都自洽）。
     *
     * 判据和 [isRecording] / [actualSampleRateHz] 是同一条：
     * **显示出来的值必须来自真实对象，不能来自「我们以为的默认值」。**
     *
     * ⚠️ 所以它**没有默认实现**：每个采集器都必须回答「你的块有多长」，
     * 答不上来的采集器会让「丢了多少毫秒」这件事无解。给个默认值
     * 等于允许一个假数字悄悄流到界面上。
     */
    val chunkDurationMs: Int

    /**
     * **硬件实际**给出的采样率；还没开始采集时是 0。
     *
     * ## 为什么要把它暴露出来
     *
     * `format.sampleRateHz` 是我们**请求**的（16 kHz），而 Android 只保证
     * 44100 一定被支持 —— 少数设备会给出别的值，而且**不报错**。
     *
     * 一旦对不上，后面每个环节都会错位（Vosk 按 16kHz 建的解码器收到 48kHz 数据、
     * 上传的 WAV 头与实际数据不符…），症状和「模型没装好」一模一样。
     *
     * ## 现在它是**信息**，不是故障
     *
     * 实现（[AudioRecordRecorder]）会按实际采样率读、再**重采样**成声明采样率
     * （见 `resampleToFormat`），所以对不上时功能仍然正常 —— 只是高频会有一点
     * 线性插值的折返。
     *
     * 保留这个属性是因为排查「这台设备上识别质量为什么差一点」时，
     * 它是唯一的线索：**日志与调试面板都读它**。
     *
     * ⚠️ 这句话曾经是**假的**：调试面板压根没读它（`ConversationDebugState`
     * 里只有「请求的格式」），于是「设备给了 48kHz」这件事只存在于 logcat 里 ——
     * 而用户不会去翻 logcat。注释说「界面上能看到」而界面看不到，
     * 比没有注释更坏。2026-09-18 补上了那条线。
     *
     * 默认实现返回 0（未知），这样假的采集器不必都去实现它。
     */
    val actualSampleRateHz: Int get() = 0

    /**
     * 实际用上的录音音源名（`VOICE_COMMUNICATION` / `VOICE_RECOGNITION` / `MIC`）。
     *
     * 还没开始采集时是空字符串。
     *
     * ## 为什么要把它说出来
     *
     * 不同音源的**平台处理**完全不同：`VOICE_COMMUNICATION` 带 AEC + AGC + NS，
     * 另两个不带。而「AI 说话时被自己打断」和「识别质量差一点」这两类抱怨，
     * 都要先知道**这台设备上到底用的是哪个音源**才谈得上排查。
     *
     * 默认空串表示「不知道」，不是「用了某个默认音源」。
     */
    val audioSourceName: String get() = ""

    /**
     * 平台回声消除**是否真的挂上了**。
     *
     * ⚠️ 这不是「我们请求了没有」，是「它到底生效了没有」。
     * `AcousticEchoCanceler.isAvailable()` 返回 false、`create()` 返回 null、
     * 或者 `enabled = true` 静默失败 —— 三种情况都只写一行日志，
     * 而它们的后果是一样的：
     * ```text
     * AI 自己的声音被麦克风收进去 → VAD 判成「孩子在说话」
     * → 超过 aiSpeakingMinSpeechMs 就触发 barge-in → **AI 把自己打断**
     * ```
     * 表现和用户报的「你说话一直都被打断」一模一样，而原因完全不同。
     *
     * 默认 `false`（不乐观）：没声明就当它没生效。
     */
    val echoCancellationActive: Boolean get() = false

    /**
     * 是否正在采集。
     *
     * ⚠️ **它必须如实反映「读循环还活着」**，而不是「`AudioRecord` 对象还在」。
     * 原来它写的是 `audioRecord != null`，而读循环出错退出之后那个字段**不会被清空** ——
     * 于是麦克风已经死了，这个值还是 true。
     */
    val isRecording: Boolean

    /**
     * 采集**意外中断**的原因；正常运行时是 null。
     *
     * ## 为什么需要它
     *
     * `AudioRecord.read()` 在会话中途失败（来电、别的应用抢麦克风、音频服务重启）
     * 时，原来的处理只是**跳出读循环**：
     * ```text
     * read() 抛异常 / 返回负值 → break → 电平清零
     * → 之后再也不产出任何音频
     * → VAD 一直报静音 → 状态机停在 Listening
     * → 界面一切正常，孩子说什么都没反应
     * ```
     * 也就是说：**麦克风死了，而整个 App 没有一处会知道**。
     *
     * 这个值与 [isRecording] 的区别是：正常 `stop()` 不会让它变成非 null，
     * 只有**意外**才设。引擎据此把「麦克风没了」说出来（并停止假装在听）。
     */
    val failureReason: StateFlow<String?>

    /** 归一化输入电平 0f ~ 1f，只用于 Debug 面板展示，不参与任何业务判断。 */
    val inputLevel: StateFlow<Float>

    /**
     * 因下游消费不及时而被丢弃的音频块数量。**会话开始时清零。**
     *
     * 这是**健康指标**：长时间大于 0 说明 ASR 链路已经在丢音 ——
     * 表现是孩子说的话漏字，而用户完全看不出来。
     *
     * ⚠️ 这个数字曾经**永远是 0**（流的溢出策略让 `tryEmit` 恒为 true），
     * 于是它在调试面板上是一句假保证。见 [AudioChunkBus] 的实测数据。
     *
     * 报警在 `ConversationEngineImpl` 里（超过阈值会进降级横幅）。
     */
    val droppedChunks: StateFlow<Long>

    /**
     * 清零丢弃计数。
     *
     * 会话开始时调用：指标的含义是「**本次对话**丢了多少」，
     * 而不是「这个进程总共丢了多少」—— 后者会一直涨，涨到说明不了任何事。
     */
    fun resetDropCount() = Unit

    /**
     * 开始采集。
     *
     * @throws io.github.rockbenben.kidsai.util.EngineException 当权限缺失或麦克风不可用时。
     *         调用方必须捕获并按可恢复错误处理（方案 §84）。
     */
    suspend fun start()

    /** 停止采集并释放硬件资源。可重复调用。 */
    suspend fun stop()

    /** 音频块流。每块长度约为 20~40ms，不要一次性缓存几秒再发送。 */
    fun audioFlow(): Flow<ByteArray>

    /** 彻底释放（含内部协程作用域）。停止服务时调用。 */
    fun release()
}

/**
 * 把设备实际给的音频转成 [format] 声明的采样率。
 *
 * ## 为什么必须有这一步（不是「可选优化」）
 *
 * 我们请求 16kHz，而**少数设备会给别的**（`AudioRecord.sampleRate` 与请求不符）。
 * 原来那种情况下只是**报一句**「识别会变成乱码，换一台设备试试」，然后继续把
 * 48kHz 的数据当成 16kHz 往下喂 —— 于是整条链路都错：
 *
 * ```text
 * VAD 的 32ms 帧实际只有 10.7ms → 所有时长阈值错位 3 倍
 *   （minSpeechMs=100 实际要 600ms 真人声；minSilenceMs=700 实际要 4.2s 真静音）
 * Silero 按 16kHz 建模，收到 48kHz 的数据 → 判定质量崩掉
 * Vosk 按 16kHz 建的解码器收到 48kHz 数据 → 解出乱码或什么都没有
 * 发给后端的 WAV 头写着 16kHz、数据却是 48kHz → 转写结果毫不相干
 * ```
 *
 * 也就是说**用户手里那台设备上，App 根本不能用**，而他看到的只是一句
 * 「换一台设备试试」—— 一句他没法照做的事。
 *
 * ## 代价与取舍
 *
 * - 采样率一致时**原样返回**（同一个实例），所以正常设备上这一步零开销。
 * - 线性插值对语音够用（和 TTS 那条路用的是同一个函数），但它**不是抗混叠滤波器**：
 *   48k→16k 这种整数抽取会把 8kHz 以上的内容折回带内。语音在高频的能量很小，
 *   对识别的影响远小于「格式完全对不上」。
 * - 低采样率（如 8kHz）升到 16kHz 只是补零插值，补不出 4kHz 以上的内容 ——
 *   但至少**时间轴是对的**，VAD 与 ASR 不再错位。
 *
 * @param actualRateHz 设备实际采样率；0 或与 [format] 一致时原样返回
 */
internal fun resampleToFormat(
    chunk: ByteArray,
    actualRateHz: Int,
    format: AudioFormat,
): ByteArray {
    if (actualRateHz <= 0 || actualRateHz == format.sampleRateHz) return chunk
    return PcmResampler.resample(chunk, actualRateHz, format.sampleRateHz)
}

/**
 * 按**设备实际采样率**算出「与 [format] 里一个 chunk 等长」的字节数。
 *
 * 读的时候要按实际采样率读够同样的**时长**，再重采样成声明采样率 ——
 * 不然一个 chunk 代表的时长会随设备而变（48kHz 下按 16kHz 的字节数读，
 * 一个 chunk 只有 6.7ms），下游「20ms 一块」的假设就全错了。
 *
 * 对齐到采样帧边界（2 字节），免得把半个采样点切开。
 */
internal fun deviceBytesForChunk(
    chunkBytes: Int,
    actualRateHz: Int,
    declaredRateHz: Int,
): Int {
    if (actualRateHz <= 0 || declaredRateHz <= 0) return chunkBytes
    if (actualRateHz == declaredRateHz) return chunkBytes
    val scaled = chunkBytes.toLong() * actualRateHz / declaredRateHz
    // 至少一个采样点，并对齐到 2 字节
    return (maxOf(scaled, 2L) / 2 * 2).toInt()
}
