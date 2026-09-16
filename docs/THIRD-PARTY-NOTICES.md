# 第三方组件与资源声明

本项目在**客户端**使用了以下第三方组件与素材。

## 关于第三方 AI 服务的密钥

方案 §45 的红线是**密钥不能被打进 APK 里发出去** —— APK 可以被反编译，
谁拿到谁就能花你的钱。所以这个仓库里没有任何密钥，构建配置里也没有。

但**使用者自己填的密钥**是另一回事，它属于运行时输入：

```text
密钥从哪来    →  使用者在「设置 → AI 供应商」里自己填
存在哪        →  加密存储（Android Keystore + AES256-GCM），不进 DataStore
会不会上传    →  不会。它只被用来直接调用使用者自己选的那家服务商
```

所以这个 App 支持两种部署方式：
1. **自带密钥（默认）** —— 使用者填自己的 Key，客户端直连供应商，不需要任何服务端
2. **自建 Backend** —— 密钥统一放在后端，客户端只连后端（适合分发给很多家庭的场景）

---

## 1. Vosk（端侧语音识别）

- 组件：`com.alphacephei:vosk-android:0.3.75`
- 用途：**本机**语音识别（默认路径）。完全离线，音频不出设备
- 许可证：Apache License 2.0
- 体积：AAR 13.5MB（含 4 个 ABI 的原生库）

**为什么用它而不是 Android 原生的 `SpeechRecognizer`**：
原生那个没有任何接受音频数据的公开方法（只有 `startListening`，
自己开麦克风）。用它就得把麦克风交出去，放弃本项目的 VAD 与 TurnDetector
（方案 §2.1）—— 那是这个产品唯一的核心。

Vosk 提供 `acceptWaveForm(byte[], int)`：我们喂 PCM，它返回文字。

### 1.1 中文小模型

- 模型：`vosk-model-small-cn-0.22`
- 来源：<https://alphacephei.com/vosk/models>
- 许可证：Apache License 2.0
- 体积：压缩后 44MB，解压后 66MB

**模型不入库**（44MB 的二进制放进 git 会让每次 clone 都变慢）。
用 `./tools/fetch-vosk-model.sh` 获取。缺失时构建**不会失败**，
但 App 会失去本机识别能力（自动回落到云端或自建后端），构建日志里会提示。

## 2. ONNX Runtime for Android

- 组件：`com.microsoft.onnxruntime:onnxruntime-android`
- **版本：1.22.0（锁定，不要随手升级）**
- 用途：在设备本地运行 Silero VAD 模型
- 许可证：MIT License
- 版权：Copyright (c) Microsoft Corporation

### 为什么锁定 1.22.0（2026-09-21 实测重定）

原锁定 1.20.0，理由里**漏了一条硬要求**：**native 库要 16 KB 对齐**。
Google Play 自 2025-11-01 起要求 targetSdk ≥ 35 的应用支持 16 KB 页，
而 1.20.0 的 `libonnxruntime4j_jni.so` 的 ELF `p_align` 只有 **4096 B**
⇒ **会被拒**（lint 只把这条报成 warning）。

**实测数据**（下载各版本 AAR，直接读 ELF program header 与二进制 manifest，
**不是抄的**）：

| 版本 | AAR 体积 | `libonnxruntime4j_jni.so` 对齐 | telemetry | 桌面原生库能在 Windows 加载 |
| --- | --- | --- | --- | --- |
| 1.20.0 | 26.6 MB | ✗ 4096 B | 无 | ✅ |
| 1.21.0 | 27.9 MB | ✗ 4096 B | 无 | ❌ |
| **1.22.0** | **27.2 MB** | **✅ 16384 B** | **无** | ❌ 缺新版 MSVC 运行时 |
| 1.30.0 | 50.6 MB | ✅ 16384 B | **有**（读 `ANDROID_ID`） | ❌ |

⇒ **1.22.0 是唯一同时满足「16 KB 对齐」与「无 telemetry」的版本**，
而且只比 1.20.0 大 0.6 MB。所以选它。

⚠️ **旧表有两处是错的**（原表写「1.21.0 ~ 1.26.0 有 telemetry」）——
实测 **1.21.0 与 1.22.0 都没有 telemetry**。那两行是按「某个版本有」外推的，
没有逐版验过。**这类表必须实测，不能外推。**

### 代价：`SileroVadModelTest` 在 Windows 上跑不了

1.22.0 的桌面版原生库要新版 MSVC 运行时，本机（Windows）加载会报
`onnxruntime.dll: 动态链接库(DLL)初始化例程失败`。
那 10 条测试因此**在本机 skip**（带明确原因，不是静默跳过）。

**证据没有丢**：CI 跑在 `ubuntu-latest` 上，那边能加载。
`SileroVadModelTest.nativeMustWorkOnCi()` 做了守卫 ——
**CI 上加载不了就直接红**，不允许跳过（静默跳过等于把证据换成一句「没跑」）。

### ⚠️ 升级 onnxruntime 前必须做的检查

1.21.0 起的版本会通过 manifest 注入一个 `ai.onnxruntime.TelemetryInitializer`
的 `ContentProvider`（`initOrder=100`，App 启动即执行）。其
`ai.onnxruntime.telemetry.HttpClient` 会读取：

- `Settings.Secure.ANDROID_ID`（持久化设备标识）
- 设备类型（`Android.Phone` / `Android.PC`）
- 电池状态、网络连通性、`java.io.tmpdir`

本产品面向儿童，方案 §54 / §55 不允许这类行为，而且该 AAR 没有提供任何
meta-data 开关。因此 `app/src/main/AndroidManifest.xml` 里已经**预先**写好了
防御性移除声明（在当前 1.20.0 下是空操作）：

```xml
<provider
    android:name="ai.onnxruntime.TelemetryInitializer"
    android:authorities="${applicationId}.onnxruntime_telemetry_initializer"
    tools:node="remove" />
```

升级后必须确认合并结果里没有它：

```bash
grep -i onnxruntime_telemetry \
  app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml
```

应当没有任何输出。同时跑一遍 `./gradlew :app:testDebugUnitTest`，
确认 `SileroVadModelTest` 仍然通过（新版本可能在开发机上直接崩 JVM）。

---

## 3. Silero VAD 模型

- 文件：`app/src/main/assets/silero_vad.onnx`
- 来源：<https://github.com/snakers4/silero-vad> → `src/silero_vad/data/silero_vad.onnx`
- 用途：语音活动检测（方案 §15）
- 许可证：MIT License
- 版权：Copyright (c) Silero Team
- SHA-256：`1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3`

模型的输入输出契约（已实测确认）：

```text
输入 input  : float32 [1, 576]   ← context(64) + frame(512)，16kHz
输入 state  : float32 [2, 1, 128] ← LSTM 状态
输入 sr     : int64   []          ← 采样率标量
输出 output : float32 [1, 1]      ← 语音概率
输出 stateN : float32 [2, 1, 128]
```

---

## 4. VAD 测试音频

- 文件：`app/src/test/resources/audio/speech_16k_mono.wav`
- 来源：<https://github.com/snakers4/silero-vad> → `tests/data/test.wav`
- 处理：截取第 50s ~ 54s 共 4 秒，转存为 16000Hz / 16-bit / mono
- 用途：**仅用于单元测试**，验证 Silero VAD 对真实语音与静音的判定
- 许可证：MIT License（同上）

该文件不会被编译进 APK。

---

## 5. 其它

AndroidX、Jetpack Compose、Kotlin Coroutines、kotlinx.serialization、OkHttp
均遵循各自的 Apache-2.0 / MIT 许可证，未做任何修改。
