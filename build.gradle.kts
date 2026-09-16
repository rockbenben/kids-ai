// 顶层构建脚本。
// 约定（方案 §94）：不在根脚本里做业务逻辑，所有模块配置留在各自模块内。
plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9 起内置 Kotlin 支持，不再需要 kotlin-android 插件
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
