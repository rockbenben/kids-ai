package io.github.rockbenben.kidsai.audio

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.testutil.awaitUntil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioRecord

/**
 * 麦克风**意外中断**之后，录音器必须能收拾干净并重新开起来。
 *
 * ## 守的是什么
 *
 * 读循环意外结束（来电、别的应用抢麦克风）时，`start()` 开头的守卫原来是
 * `if (audioRecord != null) return` —— 于是「停止 → 再开始」**直接返回、
 * 什么都没做**，而横幅上写的恰恰是「重新开始对话即可」。
 * 更糟的是调用方看不出区别：引擎照样把状态推进到 `Listening`，
 * 于是界面显示「在听」而麦克风早就没了。
 *
 * 这条用例守的就是这个**用户可见的不变量**：故障之后重新开始，必须真的在录。
 *
 * ## ⚠️ 它**没有**守住的另一半（如实记）
 *
 * 同一个改动还让「读循环意外结束时**立刻**放掉 `AudioRecord`」。
 * 那一条是为了**不一直占着麦克风**（系统的麦克风指示灯不灭），
 * 但它**在公开 API 上不可观测**：`isRecording` 两种情况都是 false，
 * 而 Robolectric 的 `ShadowAudioRecord` 也没有暴露「释放过没有」。
 *
 * 实测确认过：把那一处释放改成不执行，**这条用例照样绿** ——
 * 因为 `start()` 里的兜底清理会补上。所以：
 * ```text
 * 「重新开始能起来」   → 有用例守着 ✓
 * 「故障时立刻释放」   → 只有推理，没有测试（不可观测）
 * ```
 * 后者只能靠真机（看状态栏的麦克风指示灯灭不灭）。
 *
 * ## 怎么在 JVM 上造出「读失败」
 *
 * `ShadowAudioRecord.setSource(...)` 可以注入一个读数据源 ——
 * 让它在测试确认已开始读之后返回 ERROR_DEAD_OBJECT，模拟麦克风中断。
 */
@RunWith(AndroidJUnit4::class)
class AudioRecordRecorderFailureTest {

    private fun grantRecordPermission(app: Application) {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun `读循环意外结束后，重新开始必须真的重开`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        grantRecordPermission(app)
        val reads = AtomicInteger()
        val allowFailure = Array(2) { CountDownLatch(1) }
        ShadowAudioRecord.setSource(
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(
                    audioData: ByteArray,
                    offsetInBytes: Int,
                    sizeInBytes: Int,
                    nonBlocking: Boolean,
                ): Int {
                    val attempt = reads.getAndIncrement()
                    check(allowFailure[attempt].await(10, TimeUnit.SECONDS)) { "测试未放行第 ${attempt + 1} 次读" }
                    return android.media.AudioRecord.ERROR_DEAD_OBJECT
                }
            },
        )
        val recorder = AudioRecordRecorder(app)
        try {
            repeat(2) { attempt ->
                recorder.start()
                awaitUntil(3_000) { reads.get() == attempt + 1 }
                assertTrue("第 ${attempt + 1} 次必须真的在录", recorder.isRecording)
                org.junit.Assert.assertNull("重开时不能保留上次的故障", recorder.failureReason.value)

                // 先确认本轮确实开始读，再让它失败，不依赖 CI 的线程调度顺序。
                allowFailure[attempt].countDown()
                awaitUntil(3_000) { recorder.failureReason.value?.contains("错误码") == true }
                assertFalse("故障对外可见时，本轮必须已停止", recorder.isRecording)
            }
        } finally {
            allowFailure.forEach { it.countDown() }
            recorder.stop()
            recorder.release()
        }
    }

    @Test
    fun `正常停止不会被当成故障`() = runBlocking {
        // `stop()` 会让阻塞中的 `read()` 返回错误码 —— 不区分的话，
        // 每次正常停止都会报一次「麦克风坏了」，横幅上会一直挂着一条假故障。
        val app = ApplicationProvider.getApplicationContext<Application>()
        grantRecordPermission(app)

        val recorder = AudioRecordRecorder(app)
        recorder.start()
        recorder.stop()

        assertFalse(recorder.isRecording)
        org.junit.Assert.assertNull(
            "正常停止不该留下故障原因：${recorder.failureReason.value}",
            recorder.failureReason.value,
        )
    }
}
