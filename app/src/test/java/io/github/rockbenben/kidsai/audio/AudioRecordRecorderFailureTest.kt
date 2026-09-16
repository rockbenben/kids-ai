package io.github.rockbenben.kidsai.audio

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.testutil.awaitUntil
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
 * 让它直接抛，就等于「麦克风被抢走」。这条路径以前没法测，现在能测了。
 */
@RunWith(AndroidJUnit4::class)
class AudioRecordRecorderFailureTest {

    private fun grantRecordPermission(app: Application) {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    /** 让 `AudioRecord.read()` 直接抛 —— 模拟麦克风被别的应用抢走。 */
    private fun makeReadFail() {
        ShadowAudioRecord.setSource(
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(
                    audioData: ByteArray,
                    offsetInBytes: Int,
                    sizeInBytes: Int,
                    nonBlocking: Boolean,
                ): Int = throw IllegalStateException("模拟：麦克风被抢走")
            },
        )
    }

    @Test
    fun `读循环意外结束后，重新开始必须真的重开`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        grantRecordPermission(app)
        makeReadFail()

        val recorder = AudioRecordRecorder(app)

        recorder.start()
        assertTrue("第一次必须真的开起来（否则这条用例什么都没验）", recorder.isRecording)

        // 等它自己发现读失败
        awaitUntil(3_000) { recorder.failureReason.value != null }
        awaitUntil(3_000) { !recorder.isRecording }

        // ① 重新开始**必须真的重开**。
        //
        // 原来这里会被 `audioRecord != null` 挡回去 —— 直接 return，
        // 而调用方（引擎）看不出区别：它照样把状态推进到 Listening，
        // 于是界面显示「在听」，而麦克风早就没了。
        recorder.start()
        assertTrue(
            "重新开始之后必须真的在录 —— 否则界面会显示 Listening 而麦克风是死的",
            recorder.isRecording,
        )

        // ② 而且新的这一次也真的会读（不是「对象建了但循环没跑」）
        awaitUntil(3_000) { recorder.failureReason.value != null }
        assertFalse(recorder.isRecording)

        recorder.stop()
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
