package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `start()` / `stop()` 的**执行顺序**。
 *
 * ## 这一组守的是什么
 *
 * 两个方法都是**非挂起**的：它们只把活儿丢给协程就返回（UI 线程不能等）。
 * 而 `startInternal` 开头有一个守卫（只在 `Idle` / `Error` 时放行）——
 * 于是两个紧挨着的命令，谁先执行取决于线程调度：
 *
 * ```text
 * stop(); start()   start 可能先跑 → 被守卫丢掉
 *                   → 用户点了「开始」，什么都没发生
 *
 * start(); stop()   stop 可能先跑 → 它看到 Idle 就早退
 *                   然后 start 跑起来 → 用户点了「结束」，麦克风却还在录
 * ```
 *
 * 后者对一个「绝不在后台偷偷开麦克风」的产品来说是不能接受的 ——
 * 而两者都不会报错，只是「点了没反应」或者「停了还在录」。
 *
 * （这个竞态是写另一条测试时撞出来的：`stop()` 之后立刻 `start()`，
 *  而 `start` 被静默丢掉了，表现是测试里那个会话的计数根本没被重置。）
 *
 * ## ⚠️ 这一组**钉不住**那个交错
 *
 * 诚实地说：`commandMutex` 本身已经把两个命令串行化了，而**先 launch 的那个
 * 通常先拿到锁** —— 所以「后 launch 的先执行」这个交错没法被强制出来。
 * 变异验证过：把排队去掉，这两条用例照样全绿。
 *
 * 那它们有什么用？它们钉的是**用户可见的结果**：
 * ```text
 * 停完立刻启  → 必须在听（不能因为一次 start 被丢掉就停在 Idle）
 * 启完立刻停  → 必须停在 Idle（麦克风不能还开着）
 * ```
 * 真正的保证在 `ConversationEngineImpl.enqueueCommand` 里（让顺序不再依赖调度）。
 * 这两条用例守的是「那个保证被去掉之后，结果至少还是对的」这一层，
 * 以及将来有人把守卫改得更严时能立刻发现。
 */
class EngineCommandOrderingTest {

    private lateinit var harness: EngineHarness

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    @Test
    fun `stop 之后立刻 start —— start 不能被丢掉`() = runBlocking {
        harness = EngineHarness()
        harness.startAndAwaitListening()

        // 让「停止」慢一点，把竞态**确定性地**撑开：
        // 真实的 AudioRecord.stop() 也不是瞬时的，而 stop 期间状态仍是 Listening ——
        // 没有排队的话，紧接着的 start 会被守卫直接丢掉。
        harness.audioRecorder.stopDelayMs = 150

        harness.stop()
        harness.engine.start() // 只调这一次：不能再补一次 start，那会掩盖问题

        awaitUntil(
            timeoutMs = 3_000,
            message = "点了「开始」就该真的在听（start 被丢掉了？），实际 ${harness.state}",
        ) { harness.state is ConversationState.Listening }
    }

    @Test
    fun `start 之后立刻 stop —— 不能留下还在录的会话`() = runBlocking {
        harness = EngineHarness()

        // 不等 start 完成就立刻 stop（用户点了开始、马上又点了结束）
        harness.engine.start()
        harness.stop()

        awaitUntil(timeoutMs = 3_000, message = "结束之后应当回到 Idle，实际 ${harness.state}") {
            harness.state is ConversationState.Idle
        }
        // 再等一会，确认没有东西把它拉回 Listening —— 那意味着麦克风还开着。
        Thread.sleep(200)
        assertTrue(
            "点了「结束」就不该还在听（麦克风还开着），实际 ${harness.state}",
            harness.state is ConversationState.Idle,
        )
    }
}
