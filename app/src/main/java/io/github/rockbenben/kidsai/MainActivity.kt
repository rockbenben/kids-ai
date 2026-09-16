package io.github.rockbenben.kidsai

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.rockbenben.kidsai.app.KidsAiApplication
import io.github.rockbenben.kidsai.ui.KidsAiApp

/**
 * 唯一的 Activity。
 *
 * 它**不持有** AudioRecord，也不直接控制 ConversationEngine 的生命周期
 * （方案 §68 / §94.9）。这样屏幕旋转、Activity 重建都不会打断音频状态。
 *
 * 屏幕旋转也不会重建 Activity —— 见 AndroidManifest 里的 `configChanges`。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as KidsAiApplication).container

        setContent {
            KidsAiApp(container = container)
        }
    }
}
