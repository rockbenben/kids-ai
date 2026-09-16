package io.github.rockbenben.kidsai.audio

/**
 * 播放抽象（方案 §33 / §34）。
 *
 * 与 TTS 严格解耦：TTS 只负责「把文字变成 PCM 流」，播放由本接口负责。
 * 这样 TTS 供应商怎么换，都不影响打断逻辑。
 *
 * 最重要的能力是 [stop]：必须能在 300ms 内停掉声音并清空剩余音频（方案 §63）。
 */
interface AudioPlayer {

    val isPlaying: Boolean

    /** 开始一次播放会话。 */
    suspend fun start(format: AudioFormat)

    /** 写入一块 PCM。返回后表示数据已进入播放缓冲，不代表已经播出去。 */
    suspend fun write(pcm: ByteArray)

    /**
     * 立即停止播放并丢弃尚未播出的音频。
     *
     * 这是 barge-in 的关键路径（方案 §34 / §35）：
     * 孩子一句「不是！」，AI 必须马上闭嘴，不能把整句播完。
     */
    fun stop()

    /** 等待缓冲中的音频自然播完，然后结束会话。 */
    suspend fun finish()

    /**
     * 本次播放**已经真的播出去**了多久（毫秒）。
     *
     * ## 为什么需要它
     *
     * 实时语音在 WebSocket 模式下，**播放由客户端管**，服务端不知道播到哪了。
     * 孩子插话时必须告诉它「我只听到这里」（`conversation.item.truncate`），
     * 否则对话历史里会留着孩子**根本没听到**的后半句，
     * 后面几轮的回答就接不上了。
     *
     * ⚠️ 不能用「已写入的字节数」代替：写入 ≠ 播出。
     * `AudioTrack` 的缓冲里有几十到几百毫秒还没播出去的数据，
     * 拿写入量当播放量会**多算**——于是服务端以为孩子听完了，
     * 而实际上被打断的那半句还留在历史里。这正是要避免的那件事。
     *
     * 默认实现返回 0（假播放器不必都去实现它）。
     */
    fun playedDurationMs(): Long = 0L

    /** 释放底层资源。 */
    fun release()
}
