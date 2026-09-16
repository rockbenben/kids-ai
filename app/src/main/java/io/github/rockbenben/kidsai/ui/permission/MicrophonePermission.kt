package io.github.rockbenben.kidsai.ui.permission

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.rockbenben.kidsai.util.Logger

/**
 * 麦克风权限状态（方案 §48）。
 *
 * 设计要点：
 * - 权限只在使用时申请，**不要不停弹权限窗口**；
 * - 用户从系统设置回来后要自动重新检查（监听 ON_RESUME）；
 * - 拒绝后给出「重新授权 / 去系统设置」两条明确出路。
 */
@Stable
class MicrophonePermissionState internal constructor(
    val granted: Boolean,
    val request: () -> Unit,
    val openAppSettings: () -> Unit,
)

@Composable
fun rememberMicrophonePermissionState(): MicrophonePermissionState {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(context.hasRecordAudioPermission()) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { result ->
        granted = result
        Logger.i("Permission") { "RECORD_AUDIO granted=$result" }
    }

    val lifecycleOwner = remember(context) { context.findActivity() as? LifecycleOwner }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = context.hasRecordAudioPermission()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    return remember(granted, context) {
        MicrophonePermissionState(
            granted = granted,
            request = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
            openAppSettings = { context.openAppSettings() },
        )
    }
}

/** 当前是否已经拿到麦克风权限。 */
fun Context.hasRecordAudioPermission(): Boolean =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun Context.openAppSettings() {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (t: Throwable) {
        Logger.w("Permission", t) { "cannot open app settings" }
    }
}
