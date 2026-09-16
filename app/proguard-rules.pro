# ---------------------------------------------------------------------------
# R8 混淆规则
#
# 原则：**只保留真正需要的**。
# 每一条都写清楚「不保留会怎样」，否则后人不敢删、也不知道能不能删。
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# kotlinx.serialization
#
# 不保留会怎样：协议解析（WsEnvelope / LlmDecisionPayload）在运行时抛
# SerializationException，表现是「AI 突然不说话了」——
# 因为 DecisionParser 解析失败会保守地降级为 silent。
# ---------------------------------------------------------------------------
-keepattributes *Annotation*, InnerClasses

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 本项目里所有 @Serializable 数据类生成的 serializer
-keep,includedescriptorclasses class io.github.rockbenben.kidsai.**$$serializer { *; }
-keepclassmembers class io.github.rockbenben.kidsai.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.rockbenben.kidsai.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-dontnote kotlinx.serialization.**

# ---------------------------------------------------------------------------
# ONNX Runtime（Silero VAD，方案 §15）
#
# ⚠️ 为什么必须显式保留：onnxruntime-android **1.20.0 的 AAR 不带
# consumer proguard 规则**，而它内部靠 JNI + 反射加载模型与算子。
# 不保留的后果是 Silero VAD 初始化失败 —— 而且**不会崩**，
# 只会静默降级到能量型 VAD，判定质量下降，非常难发现。
#
# 顺带记一笔：1.30.0 的 AAR 里带了一份 proguard.txt，
# 而它的第一条就是保住 telemetry 组件（读取 ANDROID_ID 的那套）：
#     -keep class ai.onnxruntime.TelemetryInitializer { *; }
#     -keep class ai.onnxruntime.telemetry.HttpClient { *; }
# 这也是本项目锁定 1.20.0 的原因之一 —— 儿童产品不允许这类遥测。
# ---------------------------------------------------------------------------
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# ---------------------------------------------------------------------------
# androidx.security:security-crypto（API 密钥的加密存储，方案 §45）
#
# ⚠️ 不加这一条，**release 构建直接失败**（不是运行时问题）：
# ```text
# ERROR: Missing class com.google.errorprone.annotations.CanIgnoreReturnValue
#   (referenced from: com.google.crypto.tink.KeysetManager ...)
# ERROR: R8: Missing class com.google.errorprone.annotations.CheckReturnValue
# ERROR: R8: Missing class com.google.errorprone.annotations.Immutable
# ERROR: R8: Missing class com.google.errorprone.annotations.RestrictedApi
# ```
#
# 原因：它底层的 Tink 用 errorprone 的注解标注 API，而那些注解是
# **编译期只在**（`provided` 依赖），不会进 APK。R8 在运行时类路径上找不到它们，
# 就当成 missing class 报错。
#
# 所以正确的修法是 `-dontwarn`（告诉 R8 这些注解运行时不需要），
# 而**不是**把 errorprone 加进依赖 —— 那会白白把一堆编译期注解打进包里。
#
# 顺带记一笔：这个错只有构建 release 才会暴露。本地一直只跑 debug 的话，
# 它会让 `assembleRelease` 一直失败而没人发现（CI 里是有的）。
# ---------------------------------------------------------------------------
-dontwarn com.google.errorprone.annotations.**

# ---------------------------------------------------------------------------
# 崩溃可读性
#
# 保留行号能让线上崩溃栈可定位；代价是 APK 里多一张行号表。
# 这是儿童产品，出了问题要能查，所以留着。
# ---------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---------------------------------------------------------------------------
# 可选依赖的警告
#
# 这些库在运行时是可选的（缺了会走降级路径），R8 找不到它们时会报
# missing class 警告。不 -dontwarn 的话构建会失败，但补上假实现又是错的。
# ---------------------------------------------------------------------------
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
