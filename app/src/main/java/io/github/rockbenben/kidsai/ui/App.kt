package io.github.rockbenben.kidsai.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.rockbenben.kidsai.app.AppContainer
import io.github.rockbenben.kidsai.ui.navigation.AppNavigation
import io.github.rockbenben.kidsai.ui.theme.KidsAiTheme

/**
 * Compose 应用根节点（方案 §6 的 `ui/App.kt`）。
 *
 * 职责只有主题 + 背景 + 导航，不持有任何状态。
 */
@Composable
fun KidsAiApp(container: AppContainer) {
    KidsAiTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            AppNavigation(container = container)
        }
    }
}
