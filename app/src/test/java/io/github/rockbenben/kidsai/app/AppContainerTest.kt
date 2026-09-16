package io.github.rockbenben.kidsai.app

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 装配容器的**构造**。
 *
 * ## 为什么需要这么一条看起来「什么都没测」的测试
 *
 * `AppContainer` 曾经在类**中间**放过一个 `init` 块，里面启动的协程引用了
 * 声明在它**下面**的 `onDeviceModelInstaller`。Kotlin 按声明顺序初始化属性，
 * 于是那个协程读到一个还没赋值的字段：
 *
 * ```text
 * NullPointerException: Cannot invoke
 *   "OnDeviceModelInstaller.ensureInstalled(...)" because "<parameter1>" is null
 * ```
 *
 * 真机上那个协程被调度得比属性初始化慢，**碰巧**看不到问题；到了
 * Robolectric 里线程调度一变就必现。
 *
 * 这类「靠时序侥幸活着」的代码比直接崩掉更危险：它会在别人的机器上、
 * 在某个特定机型上、或者在加了某段代码之后才开始崩，而那时没人会想到
 * 是「属性初始化顺序」。
 *
 * ## 这条测试到底钉住了什么
 *
 * 老实说：它**不能**证明顺序是对的。构造一次能过，是因为这次调度恰好
 * 让协程跑在后面 —— 同一份代码可能十次里崩一次。
 *
 * 真正把这条规则固定下来的是结构本身：**`AppContainer` 只有一个 `init` 块，
 * 而且在类的最后**（见那里的注释）。那一条由构造保证，不靠测试。
 *
 * 这条测试负责的是另一半：**这个容器在 JVM 上能被构造出来**。
 * 那是「界面测试可以直接用真实容器」的前提，也是每次改装配代码后
 * 最先该确认的一件事 —— 它比在真机上发现便宜得多。
 */
@RunWith(AndroidJUnit4::class)
class AppContainerTest {

    @Test
    fun `能在 JVM 上被构造出来，且各层都装上了`() {
        val container = AppContainer(ApplicationProvider.getApplicationContext())

        try {
            // 每一层都必须真的装上了 —— 漏掉任何一层，症状都是
            // 「界面上一切正常但功能不出声」，而不是崩溃。
            assertNotNull(container.vadEngine)
            assertNotNull(container.asrEngine)
            assertNotNull(container.turnDetector)
            assertNotNull(container.chatEngine)
            assertNotNull(container.ttsEngine)
            assertNotNull(container.conversationEngine)
            assertNotNull(container.conversationSession)

            // 名字是空串的话，调试面板上会显示成一片空白。
            assertTrue("ASR 层的名字不该是空的", container.asrEngine.name.isNotBlank())
            assertTrue("LLM 层的名字不该是空的", container.llmProvider.name.isNotBlank())
            assertTrue("TTS 层的名字不该是空的", container.ttsEngine.name.isNotBlank())
        } finally {
            container.shutdown()
        }
    }
}
