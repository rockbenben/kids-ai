package io.github.rockbenben.kidsai.ui.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「自建后端地址」的输入校验。
 *
 * 这个函数很小，但它拦的是一个**用户一定会踩**的坑：
 * 后端地址是 `ws://192.168.1.10:8080/ws`，而用户很自然会把
 * `192.168.1.10:8080/ws` 直接粘进去（少了 scheme）。
 *
 * 少了 scheme 之后 OkHttp 会把它当成非法 URL 抛异常，
 * 而界面上表现出的现象和「地址填错了」**完全一样** ——
 * 用户没有任何线索知道要加 `ws://`。
 *
 * 所以这里在输入阶段就把形状不对的地址标出来，而不是等连接失败。
 */
class ServerUrlValidationTest {

    @Test
    fun `合法地址通过`() {
        assertTrue(isPlausibleServerUrl("ws://192.168.1.10:8080/ws"))
        assertTrue(isPlausibleServerUrl("wss://kids.example.com/ws"))
        assertTrue(isPlausibleServerUrl("ws://localhost:8080"))
        assertTrue("两端空白不该导致误判", isPlausibleServerUrl("  ws://10.0.0.2:8080/ws  "))
    }

    @Test
    fun `少了 scheme 会被标出来`() {
        // 这是最常见的输入错误
        assertFalse(isPlausibleServerUrl("192.168.1.10:8080/ws"))
        assertFalse(isPlausibleServerUrl("kids.example.com/ws"))
    }

    @Test
    fun `http 协议会被标出来`() {
        // 后端是 WebSocket，不是 HTTP。写成 http:// 连不上，
        // 而且报错信息不会说「你协议写错了」。
        assertFalse(isPlausibleServerUrl("http://192.168.1.10:8080/ws"))
        assertFalse(isPlausibleServerUrl("https://kids.example.com/ws"))
    }

    @Test
    fun `只有 scheme 没有主机名会被标出来`() {
        assertFalse(isPlausibleServerUrl("ws://"))
        assertFalse(isPlausibleServerUrl("ws:///ws"))
        assertFalse(isPlausibleServerUrl("ws://:8080"))
    }

    @Test
    fun `空字符串不算非法 —— 留空是合法的选择`() {
        // 留空 = 不用后端（本机 TTS 仍能工作）。
        // 把它标成「错误」会让用户以为必须填，而其实这是个可选项。
        assertFalse(isPlausibleServerUrl(""))
        assertFalse(isPlausibleServerUrl("   "))
    }

    // -----------------------------------------------------------------------
    // 明文连接：这一组守的是一个真实踩过的坑
    //
    // Android 从 API 28 起默认禁止明文流量，而 `ws://` 就是明文 ——
    // 连接会被系统直接掐断，报错只在 logcat 里。
    // 用户看到的现象是「界面一切正常，但孩子说话屏幕上一个字都不出现」。
    //
    // 所以 debug 变体的 manifest 放开了明文，release 保持禁止（见
    // app/src/debug/AndroidManifest.xml），并在**输入阶段**就把问题说清楚。
    // -----------------------------------------------------------------------

    @Test
    fun `debug 包允许 ws 明文，方便连局域网后端`() {
        assertNull(serverUrlProblem("ws://192.168.1.10:8080/ws", isDebugBuild = true))
    }

    @Test
    fun `正式版拒绝 ws 明文，并告诉用户两条出路`() {
        val problem = serverUrlProblem("ws://192.168.1.10:8080/ws", isDebugBuild = false)

        assertNotNull("正式版必须拦下明文连接", problem)
        assertTrue("要说清为什么：$problem", problem!!.contains("明文"))
        assertTrue("要给出去哪儿改：$problem", problem.contains("wss://"))
        assertTrue("另一条出路也要说：$problem", problem.contains("debug"))
    }

    @Test
    fun `正式版允许 wss`() {
        assertNull(serverUrlProblem("wss://kids.example.com/ws", isDebugBuild = false))
    }

    @Test
    fun `留空在任何变体下都不算错`() {
        assertNull(serverUrlProblem("", isDebugBuild = true))
        assertNull(serverUrlProblem("   ", isDebugBuild = false))
    }

    @Test
    fun `形状不对的地址在任何变体下都报错`() {
        assertNotNull(serverUrlProblem("192.168.1.10:8080/ws", isDebugBuild = true))
        assertNotNull(serverUrlProblem("http://192.168.1.10:8080/ws", isDebugBuild = false))
        assertNotNull(serverUrlProblem("ws://", isDebugBuild = true))
    }
}
