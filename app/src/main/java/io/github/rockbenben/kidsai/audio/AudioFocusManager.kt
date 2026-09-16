package io.github.rockbenben.kidsai.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import io.github.rockbenben.kidsai.util.Logger

/**
 * 音频焦点管理（方案 §36）。
 *
 * 目的：AI 说话时应该体面地拿到焦点；被电话、其它播放器等抢占时，
 * 应该立刻知道自己「不再是当前音频主体」，从而调整 VAD 灵敏度并暂停播放。
 */
interface AudioFocusManager {

    val hasFocus: Boolean

    fun requestFocus(): Boolean

    fun abandonFocus()
}

/** 基于 [AudioManager] 的实现。 */
class AndroidAudioFocusManager(context: Context) : AudioFocusManager {

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    private var focused: Boolean = false

    private var focusRequest: AudioFocusRequest? = null

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> focused = true
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            -> focused = false
        }
        Logger.d(TAG) { "audio focus changed: $change focused=$focused" }
    }

    override val hasFocus: Boolean get() = focused

    override fun requestFocus(): Boolean {
        val manager = audioManager ?: return false
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(listener)
            .build()
        focusRequest = request
        focused = try {
            manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "requestAudioFocus failed" }
            false
        }
        return focused
    }

    override fun abandonFocus() {
        val manager = audioManager
        val request = focusRequest
        if (manager != null && request != null) {
            try {
                manager.abandonAudioFocusRequest(request)
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "abandonAudioFocus failed" }
            }
        }
        focusRequest = null
        focused = false
    }

    private companion object {
        const val TAG = "AudioFocus"
    }
}
