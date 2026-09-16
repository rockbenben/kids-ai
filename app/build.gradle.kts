import org.jetbrains.kotlin.gradle.dsl.JvmTarget
// Kotlin DSL 脚本里 java.util 不是默认可见的，读 keystore.properties 需要它
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // AGP 9 内置 Kotlin 支持，这里不再声明 kotlin-android
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.rockbenben.kidsai"
    compileSdk = libs.versions.compileSdk.get().toInt()

    /**
     * Release 签名。
     *
     * 为什么必须显式处理：`assembleRelease` 在没有 signingConfig 时产出的是
     * **unsigned APK** —— 名字看起来正常，但**装不上**（`adb install` 报
     * `INSTALL_PARSE_FAILED_NO_CERTIFICATES`，而且这句话不会告诉你是没签名）。
     * 「生产 APK 装不上」这种事只在发版那天才暴露，所以这里要提前说清楚。
     *
     * 密钥从 `keystore.properties`（**已 gitignore**）或环境变量读，两者都没有时
     * 就不配置签名 —— 构建照常成功，但会在结束时打出警告说明这个 APK 装不上。
     *
     * keystore.properties 格式：
     * ```properties
     * storeFile=/absolute/path/to/release.jks
     * storePassword=...
     * keyAlias=...
     * keyPassword=...
     * ```
     */
    val keystorePropertiesFile = rootProject.file("keystore.properties")
    // ⚠️ 必须写短名 `Properties`，不能写 `java.util.Properties` ——
    // 在 Gradle Kotlin DSL 的脚本作用域里，`java` 会被解析成 Project 的
    // java 扩展（JavaPluginExtension），而不是 java 包，
    // 于是 `java.util.Properties()` 报的是 `Unresolved reference 'util'`，
    // 完全看不出真正的原因。这就是上面那行 import 存在的原因。
    val keystoreProperties = Properties().apply {
        if (keystorePropertiesFile.exists()) {
            keystorePropertiesFile.inputStream().use { load(it) }
        }
    }
    val releaseStoreFile: String? =
        (keystoreProperties.getProperty("storeFile") ?: System.getenv("KIDSAI_KEYSTORE_FILE"))
            ?.takeIf { it.isNotBlank() }
    val hasReleaseKeystore = releaseStoreFile != null && file(releaseStoreFile).exists()

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = keystoreProperties.getProperty("storePassword")
                    ?: System.getenv("KIDSAI_KEYSTORE_PASSWORD")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                    ?: System.getenv("KIDSAI_KEY_ALIAS")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                    ?: System.getenv("KIDSAI_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "io.github.rockbenben.kidsai"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 方案 §45 硬性要求：客户端不允许携带任何第三方 API Key。
        // 这里只暴露一个**自建 Backend** 的地址，默认空字符串 = 未配置。
        // 未配置时 WebSocket 会明确进入 NetworkState.NOT_CONFIGURED，
        // 界面上会挂出一条「去设置里填地址」的横幅，而不是静默地什么都不做。
        //
        // 开发时这样注入：
        //   ./gradlew assembleDebug -Pkidsai.serverUrl=wss://your-backend.example/ws
        val kidsAiServerUrl: String = (findProperty("kidsai.serverUrl") as String?)
            ?.trim()
            .orEmpty()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$kidsAiServerUrl\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // R8：混淆 + 裁掉没用的代码。
            //
            // 之前这里是 false，于是 proguard-rules.pro **从来没被应用过** ——
            // 一个看起来权威但什么都不做的配置（这类「假配置」在项目里
            // 已经抓到好几个了）。
            //
            // ⚠️ 开启之后**必须重新验证**：R8 可能裁掉 ONNX Runtime 或
            // kotlinx.serialization 在运行时才用到的类，而这类问题
            // 只在运行时暴露。keep 规则见 proguard-rules.pro。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 没配密钥就不设 signingConfig → 产出 unsigned APK（装不上），
            // 由下面的 afterEvaluate 警告说明。
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    /**
     * Release 包必须知道后端在哪 —— 否则这个 APK 是**装上去也没用的**。
     *
     * 之前踩过的坑：产出一个 release APK，装到机器上，界面上一切正常，
     * 说什么都没反应。真正的原因只是构建时没传 `-Pkidsai.serverUrl`，
     * 而这件事在构建日志里**一个字都没提**。
     *
     * 这里刻意**不 fail 构建**（CI 上没有生产地址，也不该有），而是把它
     * 打成一段显眼的警告。想让构建直接失败就加
     * `-Pkidsai.requireServerUrl=true`（发版脚本里应该打开）。
     */
    afterEvaluate {
        val rawServerUrl = (findProperty("kidsai.serverUrl") as String?)?.trim().orEmpty()
        val serverUrlConfigured = rawServerUrl.isNotEmpty()
        val mustHaveUrl = (findProperty("kidsai.requireServerUrl") as String?) == "true"

        if (!serverUrlConfigured) {
            val message = buildString {
                appendLine()
                appendLine("=".repeat(78))
                appendLine("ℹ️  这个 release APK 没有内置后端地址。")
                appendLine()
                appendLine("   这是**正常的**，不是错误 —— 客户端支持两条路，任意一条配好即可：")
                appendLine("     1) 使用者在「设置 → AI 供应商」里填自己的 API Key（不需要任何服务端）")
                appendLine("     2) 在「设置 → 自建后端地址」里填你的后端地址")
                appendLine()
                appendLine("   两条都没配的话，装到设备上的表现是：界面正常，但「孩子说话 → 没有识别文本 / AI 不回复」。")
                appendLine("   界面上会有横幅说明原因，所以用户不会完全摸不着头脑。")
                appendLine()
                appendLine("   想把地址内置进去（使用者就不用填了）：")
                appendLine("     ./gradlew assembleRelease -Pkidsai.serverUrl=wss://你的后端/ws")
                appendLine("=".repeat(78))
            }
            if (mustHaveUrl) {
                throw GradleException("$message\n（-Pkidsai.requireServerUrl=true 时缺地址直接失败）")
            }
            logger.warn(message)
        }

        /**
         * Release 包注入 `ws://` 会**静默连不上**。
         *
         * Android 从 API 28 起默认禁止明文流量，而 `ws://` 就是明文 ——
         * 连接被系统直接掐断，报错只在 logcat 里，界面上一点提示都没有。
         *
         * debug 变体的 manifest 放开了明文（见 app/src/debug/AndroidManifest.xml），
         * release 没有。所以这里必须提醒 —— 否则又是一个「装上去没反应」。
         */
        if (serverUrlConfigured && rawServerUrl.startsWith("ws://")) {
            logger.warn(
                buildString {
                    appendLine()
                    appendLine("=".repeat(78))
                    appendLine("⚠️  release 包注入了明文地址（ws://）—— 这个 APK 连不上那个后端。")
                    appendLine()
                    appendLine("   Android 从 API 28 起默认禁止明文流量，ws:// 会被系统拦掉，")
                    appendLine("   而报错只在 logcat 里（CLEARTEXT communication ... not permitted）。")
                    appendLine("   界面上的表现是「一切正常，但孩子说话一个字都不出现」。")
                    appendLine()
                    appendLine("   两条路：")
                    appendLine("     1) 公网后端 → 用 wss://（配 TLS 证书，Caddy 一行搞定）")
                    appendLine("     2) 局域网后端 → 用 debug 包，它放开了明文")
                    appendLine()
                    appendLine("   注意：如果这个包是给「使用者自己填 API Key」用的，那这行警告可以忽略 ——")
                    appendLine("   供应商的地址都是 https://，不走这条明文通道。")
                    appendLine("=".repeat(78))
                },
            )
        }

        /**
         * 端侧识别模型不在 assets 里。
         *
         * 模型是 44MB 的二进制，**不入库**（会让每次 clone 都变慢），
         * 靠 `tools/fetch-vosk-model.sh` 取。所以「clone 完直接构建」这条路
         * 一定会缺模型 —— 这不是错误，但必须说出来。
         *
         * 不说的话，产出的 APK 是「本机识别永远不可用」的版本：
         * 界面上会显示「本机模型没装上」，用户以为自己哪里配错了，
         * 而真正的原因是构建的人少跑了一个脚本。
         */
        // ⚠️ 和下面 `requireServerUrl` 是同一个模式：**发版时应该有强制开关**。
        //
        // 缺模型不会让构建失败，产出的 APK 是「本机识别永远不可用」的版本 ——
        // 而本机识别是**默认路径**（不需要任何配置就能用）。装到设备上的表现是
        // 「孩子说话一个字都没有」，用户只会以为自己哪里配错了。
        // 所以发版时用 `-Pkidsai.requireDeviceModel=true` 直接失败。
        val mustHaveModel = (findProperty("kidsai.requireDeviceModel") as String?) == "true"

        val deviceModelZip = layout.projectDirectory
            .file("src/main/assets/vosk/vosk-model-small-cn-0.22.zip")
            .asFile
        if (!deviceModelZip.exists()) {
            logger.warn(
                buildString {
                    appendLine()
                    appendLine("=".repeat(78))
                    appendLine("ℹ️  assets 里没有端侧识别模型，这个 APK 的本机识别不可用。")
                    appendLine()
                    appendLine("   模型不入库（44MB），取一次：")
                    appendLine("     ./tools/fetch-vosk-model.sh")
                    appendLine()
                    appendLine("   缺失时构建**不会失败**：App 仍然能跑，本机识别那条路会")
                    appendLine("   显示「模型没装上」，识别回落到云端或自建后端（如果配了的话）。")
                    appendLine("   两条都没配的话，孩子说话就不会有任何文字。")
                    appendLine("=".repeat(78))
                },
            )
            if (mustHaveModel) {
                throw GradleException(
                    "assets 里没有端侧识别模型 —— 这个 APK 的本机识别不可用，" +
                        "而它是默认路径。先跑 ./tools/fetch-vosk-model.sh 再发版。" +
                        "\n（-Pkidsai.requireDeviceModel=true 时缺模型直接失败）",
                )
            }
        }

        if (!hasReleaseKeystore) {
            logger.warn(
                buildString {
                    appendLine()
                    appendLine("=".repeat(78))
                    appendLine("⚠️  没有配置 release 签名 —— assembleRelease 产出的是 **unsigned APK，装不上**。")
                    appendLine()
                    appendLine("   安装时报的是 INSTALL_PARSE_FAILED_NO_CERTIFICATES，")
                    appendLine("   而这句话不会告诉你是「没签名」，很容易被当成 APK 损坏。")
                    appendLine()
                    appendLine("   两种做法：")
                    appendLine("     1) 只是想装机试一下 → 用 debug 包（已用 debug keystore 签过）：")
                    appendLine("          ./gradlew :app:assembleDebug -Pkidsai.serverUrl=ws://<你的后端>/ws")
                    appendLine("     2) 真要发版 → 在仓库根目录建 keystore.properties（已 gitignore）：")
                    appendLine("          storeFile=/绝对路径/release.jks")
                    appendLine("          storePassword=… / keyAlias=… / keyPassword=…")
                    appendLine("=".repeat(78))
                },
            )
        }
    }

    /**
     * ABI splits（方案 §15 引入 Silero VAD 的代价控制）。
     *
     * onnxruntime-android 1.20.0 内含 4 个 ABI 的原生库，合计约 51MB（AAR 27.9MB）：
     *   arm64-v8a 17.6MB / armeabi-v7a 12.3MB / x86 20.3MB / x86_64 20.3MB
     * 如果打进同一个 APK，安装包会大到不可接受。
     *
     * 因此这里按 ABI 拆包，每个 APK 只带自己那一份原生库。
     * 上架 Google Play 时改用 App Bundle（AAB），Play 会自动按设备下发对应的 ABI。
     *
     * ⚠️ **ABI 拆分与 AAB 不能同时开** —— 同时开会直接构建失败：
     * ```text
     * Execution failed for task ':app:buildReleasePreBundle'
     *   > Multiple shrunk-resources files found in directory '…/minifyReleaseWithR8':
     *     [arm64-v8a, armeabi-v7a, x86_64]
     *     Please disable building multiple APKs when building an Android app bundle.
     * ```
     * 所以这里**按当前要跑的任务自动判断**：只要命令行里出现 `bundle`，
     * 就关掉 ABI 拆分。两条路各自都留得下 ——
     * ```text
     * ./gradlew :app:assembleRelease   → 三个按 ABI 拆分的 APK（直装 / GitHub Release）
     * ./gradlew :app:bundleRelease     → 一个 AAB（Play 要的形态）
     * ```
     *
     * ⚠️ **尖角：两者必须分两次调用。** 判断是按**整个调用**做的，
     * 所以 `./gradlew :app:assembleRelease :app:bundleRelease` 会让
     * ABI 拆分也一起关掉 —— 产出一个 **85.8MB 的 universal APK**，
     * 正好是这里刻意要避免的东西（而且不会报错，只会得到一个更大的包）。
     * CI 因此把它们拆成两步跑（见 `.github/workflows/ci.yml`）。
     * 刻意不生成 universalApk —— 那正好等于我们想避免的巨大包。
     * 也不包含 x86（已淘汰的模拟器架构）。
     */
    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.none {
                it.contains("bundle", ignoreCase = true)
            }
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 模型是只读的，压缩后可以直接从 APK 里读流，不必解压到磁盘
        jniLibs {
            // ONNX Runtime 官方建议保持传统打包方式，避免个别机型上
            // 直接 mmap APK 内 .so 时的兼容问题。
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += "onnx"
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            /**
             * Robolectric 需要真实的资源表，否则 `stringResource()` 拿不到东西 ——
             * 而 Compose 界面测试的全部意义就是断言「界面上有没有那句话」。
             * 不开这个开关时，界面测试会因为资源找不到而失败，
             * 错误信息还指向资源 id 而不是这里，很难定位。
             */
            isIncludeAndroidResources = true
        }
    }

    lint {
        /**
         * 「写了但没人用」必须让构建失败，不能只是一个 warning。
         *
         * 这条规则抓到过一个真实的严重问题：设置页声明了
         * `onServerUrlChange` / `onTtsEngineModeChange` 两个参数、导入了
         * `OutlinedTextField` 与 `RadioButton`、字符串资源也都在 ——
         * **唯独没有渲染控件**。
         *
         * 于是用户拿到装好的 APK 之后，在 App 里根本找不到填后端地址的地方，
         * 而界面上没有任何东西提示他「你缺这一步」。
         * Kotlin 不会对未使用的函数参数报警，未使用的 import 也只是 warning，
         * 唯一能机械发现的信号就是 lint 的 UnusedResources —— 而它默认是 warning。
         *
         * 代价是：以后写完字符串资源必须马上用上，否则构建失败。
         * 这正是我们想要的方向（「先写资源、后写 UI」的中间态本来就不该提交）。
         */
        error += setOf("UnusedResources")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // --- AndroidX 基础 ---
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    // --- Lifecycle / ViewModel / StateFlow ---
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // --- Compose (BOM 统一版本) ---
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // --- Navigation ---
    implementation(libs.androidx.navigation.compose)

    // --- DataStore（方案 §70：设置项一律走 DataStore，不用 SharedPreferences）---
    implementation(libs.androidx.datastore.preferences)

    // 加密存储：**只有 API 密钥**用它（普通设置仍然走 DataStore）。
    // 见 data/settings/ApiKeyStore.kt 的说明。
    implementation(libs.androidx.security.crypto)

    // --- Kotlin 生态 ---
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // --- 网络（仅用于后续阶段的 Backend WebSocket 通道，Phase 2 不接真实服务）---
    implementation(libs.okhttp)

    // --- 端侧推理：Silero VAD（方案 §15）---
    // 注意：这个 AAR 会通过 manifest 注入一个 telemetry ContentProvider，
    // 它会读取 ANDROID_ID 等设备信息。我们在 AndroidManifest 里用
    // tools:node="remove" 显式移除了它，见 app/src/main/AndroidManifest.xml。
    implementation(libs.onnxruntime.android)

    // --- 端侧语音识别：Vosk（方案 §17 的「本机识别」）---
    // 完全离线、免费、音频不出设备。选它的理由见 libs.versions.toml 的注释。
    implementation(libs.vosk.android)

    // --- 测试 ---
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // 桌面版 onnxruntime：让 Silero 模型的真实推理可以在 JVM 单元测试里被验证，
    // 不必依赖真机或模拟器。
    testImplementation(libs.onnxruntime.jvm)
    // 起一个真实的本地 WebSocket 服务，端到端验证连接 / 收发 / 重连
    testImplementation(libs.mockwebserver)

    // Compose 界面测试跑在 JVM 上（Robolectric 提供假的图形层，不需要 GPU）。
    //
    // 这一组依赖的意义：**「控件声明了但没渲染」这类 bug 必须能被机械发现**。
    // 设置页的服务器地址输入框就是这样漏掉的 —— 参数在、字符串在、import 在，
    // 唯独没有渲染，而 Compose 界面测试是唯一能直接断言「界面上有没有这个控件」的手段。
    // 只用 instrumented 测试的话，CI 上跑不了，本机沙箱里模拟器也起不来。
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    // ui-test-manifest 提供 ComponentActivity，createComposeRule 需要它
    testImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
