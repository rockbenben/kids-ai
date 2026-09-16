package io.github.rockbenben.kidsai

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.app.KidsAiApplication
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 设备上的最小冒烟测试。
 *
 * 只验证一件事：Application 起来后依赖容器可用。
 * 真实音频采集需要 RECORD_AUDIO 权限与真机麦克风，属于 Phase 1 的**人工**验收范围
 * （方案 §110），不放在自动化测试里假装通过。
 */
@RunWith(AndroidJUnit4::class)
class KidsAiApplicationTest {

    @Test
    fun applicationContainerIsReady() {
        val application = ApplicationProvider.getApplicationContext<KidsAiApplication>()

        assertNotNull(application.container)
        assertNotNull(application.container.conversationEngine)
        assertNotNull(application.container.audioRecorder)
    }
}
