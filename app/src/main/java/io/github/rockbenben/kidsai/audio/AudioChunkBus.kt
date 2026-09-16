package io.github.rockbenben.kidsai.audio

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 音频块的广播通道，外加**丢弃计数**。
 *
 * ## 为什么单独一个类
 *
 * 因为这里出过一个「**永远为 0 的计数器**」，而它骗过了所有人：
 *
 * ```text
 * 代码写的是        if (!flow.tryEmit(chunk)) dropCount += 1
 * 流的策略却是      onBufferOverflow = BufferOverflow.DROP_OLDEST
 * 而那种策略下      tryEmit **永远返回 true**（它靠悄悄丢掉最旧的一块来腾位置）
 * 结果              dropCount 一次都不会累加
 * ```
 *
 * 危害不是「少一个指标」，而是调试面板上那个 `dropped chunks: 0`
 * 是一句**假保证**：用户看到它以为音频没丢，而音频正在被静默丢掉 ——
 * 表现就是孩子说的话漏字，而没有任何线索。
 *
 * 实测（订阅已建立、慢消费者、容量 2、连推 10 块）：
 * ```text
 * DROP_OLDEST   tryEmit 返回 false 的次数 = 0
 * SUSPEND       tryEmit 返回 false 的次数 = 8
 * ```
 *
 * 所以这里的策略是 **SUSPEND**（默认值，刻意不写出来），配合 `tryEmit` 的语义：
 * **不挂起**，满了就丢掉**新的**那块，并如实返回 false。
 * `AudioChunkBusTest` 钉住了这一条 —— 有人改回 DROP_OLDEST 时会立刻变红。
 */
internal class AudioChunkBus(bufferChunks: Int) {

    private val flow = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = bufferChunks,
        // ⚠️ 这里**不要**加 onBufferOverflow —— 见类注释里的实测数据。
    )

    private val _dropCount = MutableStateFlow(0L)

    /** 因下游处理不过来而被丢弃的音频块数量。 */
    val dropCount: StateFlow<Long> = _dropCount.asStateFlow()

    fun asFlow(): Flow<ByteArray> = flow.asSharedFlow()

    /**
     * 送一块音频。
     *
     * @return 是否真的送出去了；false 表示被丢弃（此时 [dropCount] 已 +1）
     */
    fun offer(chunk: ByteArray): Boolean {
        val emitted = flow.tryEmit(chunk)
        if (!emitted) _dropCount.value += 1
        return emitted
    }

    /**
     * 清零。
     *
     * 在**会话开始时**调用：这个指标是「本次对话丢了多少」，
     * 而不是「这个进程总共丢了多少」—— 后者会一直涨，涨到再也说明不了任何事。
     */
    fun resetDropCount() {
        _dropCount.value = 0
    }
}
