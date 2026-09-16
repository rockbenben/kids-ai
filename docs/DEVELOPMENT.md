# 开发与架构指南 · AI 小伙伴

本文档面向参与本项目开发、维护与二次开发的工程师。普通用户请参阅根目录 [README.md](../README.md)。

---

## 目录

1. [环境要求与构建命令](#1-环境要求与构建命令)
2. [项目架构与核心链路](#2-项目架构与核心链路)
3. [目录结构](#3-目录结构)
4. [工程规范与红线](#4-工程规范与红线)
5. [参考后端与 WebSocket 协议](#5-参考后端与-websocket-协议)
6. [Release 构建、签名与混淆验证](#6-release-构建签名与混淆验证)
7. [质量门禁与测试工具链](#7-质量门禁与测试工具链)

---

## 1. 环境要求与构建命令

### 1.1 环境要求

- **JDK**：OpenJDK 21（推荐 Temurin 21）
- **Android SDK**：
  - `compileSdk = 37`（Platform `android-37.0`）
  - `minSdk = 26`（Android 8.0）
  - `targetSdk = 37`
  - `build-tools = 37.0.0`
- **Gradle**：8.14.3（包装器内置）+ Android Gradle Plugin (AGP) 8.9.1
- **Node.js**：>= 20（用于 `backend/` 参考后端）
- **Python**：>= 3.9（用于 `tools/` 自动化门禁脚本）

### 1.2 常用构建命令

```bash
# 1. 编译 Debug APK
./gradlew :app:assembleDebug

# 2. 编译 Release APK（按 ABI 拆分成 3 个轻量安装包）
./gradlew :app:assembleRelease

# 3. 构建 Google Play AAB 格式（与拆分互斥，自动切换单 AAB 形态）
./gradlew :app:bundleRelease

# 4. 运行单元测试（纯 JVM，Robolectric 驱动 Compose UI 测试，无需物理设备）
./gradlew :app:testDebugUnitTest

# 5. 代码 Lint 静态检查
./gradlew :app:lintDebug
```

---

## 2. 项目架构与核心链路

本项目的核心目标不是简单的「语音 → ASR → LLM → TTS」，而是解决儿童语音对话的核心体验缺陷：**不抢话、抗噪音、低延迟打断、默认离线保隐私**。

### 2.1 核心数据流

```text
AudioRecord (16kHz PCM)
    │
    ▼
Silero VAD (ONNX Runtime 本地模型 / 能量降级)
    │
    ▼
Speech Classifier (语气词/噪音/有效语音分类)
    │
    ▼
ASR Provider (本机 Vosk 离线识别 / 云端直连 / WebSocket)
    │
    ▼
Turn Detector (语义完整性 + 自适应等待时延)
    │
    ▼
Response Decision (silent / backchannel 短反馈 / question / normal)
    │
    ▼
LLM Provider (自带密钥直连 / 参考后端)
    │
    ▼
Safety Filter (儿童敏感词与价值观兜底过滤)
    │
    ▼
TTS Engine (自建后端 / 云端直连 / Android 系统 TTS 本地兜底)
    │
    ▼
Barge-in (打断检测：孩子一开口立即停播 TTS，重置监听)
```

### 2.2 打断（Barge-in）与伪双工设计

1. **出声前的静默期防误触**：从「决定回复」到「TTS 第一个音频块出声」之间存在生成延迟。在这一窗口期，系统维持严格的静音过滤，避免呼吸声误判为打断。
2. **AI 播放时的动态门槛**：当 TTS 正在发声时，为防止扬声器回音或轻微杂音误打断，打断判定阈值自动抬升为 `aiSpeakingMinSpeechMs`（严格要求持续连续语音）。
3. **毫秒级停播**：一旦确认为儿童打断，立即 cancel 当前 TTS 协程、清空音频播放队列、向后端发送打断通知，并保留前序 Pre-roll 缓冲无缝转入新的拾音轮次。

### 2.3 密钥安全与加密存储

- **零硬编码**：应用中没有任何硬编码的 API Key，代码与构建配置均不含第三方密钥。
- **Android Keystore 加密**：用户填入的 API Key 通过 Android Keystore 生成主密钥，使用 `AES/GCM/NoPadding`（256 位）加密后保存在持久化存储中，不进入明文 DataStore，也不随诊断日志上报。
- **直连通信**：自带密钥模式下，客户端直接向供应商官方 API 发起 TLS 请求，不通过第三方中间服务器。

---

## 3. 目录结构

```text
040/
├── app/                                # Android 客户端主工程
│   ├── build.gradle.kts                # 应用级构建脚本与签名配置
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml     # 清单文件（权限与前台服务）
│       │   ├── assets/
│       │   │   ├── silero_vad.onnx     # Silero VAD 模型（本地轻量语音活动检测）
│       │   │   └── vosk/               # 端侧中文离线 ASR 模型目录
│       │   ├── java/io/github/rockbenben/kidsai/
│       │   │   ├── ai/                 # 大模型抽象与供应商直连实现 (OpenAI/DeepSeek 等)
│       │   │   ├── asr/                # 语音识别引擎 (Vosk 本地 / 云端 WebSocket)
│       │   │   ├── audio/              # 音频录制、采样缓冲与电平计算
│       │   │   ├── conversation/       # 会话状态机、事件循环与前台服务
│       │   │   ├── network/            # WebSocket 客户端与连接监控
│       │   │   ├── safety/             # 儿童安全词过滤与合规屏障
│       │   │   ├── settings/           # 用户设置、密钥加密存储 (Keystore)
│       │   │   ├── tts/                # 语音合成引擎 (流式/系统本地兜底)
│       │   │   ├── turn/               # TurnDetector（轮次结束检测与语义完整性）
│       │   │   ├── ui/                 # Jetpack Compose 界面与调试面板
│       │   │   └── vad/                # VAD 分段器与推断封装
│       │   └── res/                    # 界面资源、主题与图标
│       └── test/                       # 单元测试与 Robolectric 界面测试（1180 用例）
├── backend/                            # 参考 Backend（Node.js）
│   ├── package.json
│   ├── Dockerfile                      # 容器化镜像定义
│   ├── docker-compose.yml              # Caddy + 自动 HTTPS 编排
│   ├── src/
│   │   ├── index.js                    # 服务启动入口
│   │   ├── server.js                   # WebSocket 调度器
│   │   └── protocol.js                 # 消息协议封装
│   └── test/                           # 后端协议测试（117 用例）
├── docs/                               # 核心技术文档集
│   ├── ANDROID-TECHNICAL-SPEC.md       # 原始技术方案规范
│   ├── CODE-REVIEW.md                  # 代码审查报告与并发缺陷复盘
│   ├── DEFINITION-OF-DONE.md           # 交付标准与测试逐条对照表
│   ├── DEV-ENVIRONMENT.md              # 开发环境排坑记录
│   ├── DEVELOPMENT.md                  # 本文档：架构与开发手册
│   ├── ENGINEERING-DETAILS.md          # 深度工程复盘（测试全绿功能却坏的教训）
│   ├── EXPERIENCE-BLOG.md              # 面向公众的技术博客与四条技术路径对比
│   ├── GIT-HISTORY-LOSS.md             # Git 历史事故与数据防护纪律
│   ├── PRIVACY.md                      # 隐私政策（完全离线与儿童隐私承诺）
│   ├── REAL-DEVICE-CHECKLIST.md        # 真机验收清单（场景 A~J）
│   ├── RELEASE-READINESS.md            # 发布就绪检查（16KB 对齐/签名/AAB）
│   └── THIRD-PARTY-NOTICES.md          # 第三方开源组件与许可证清单
├── release-artifacts/                  # 发布安装包归档
│   └── 0.1.0/                          # v0.1.0 各 ABI APK 与 AAB
└── tools/                              # 工程质量守卫与自动化脚本
    ├── check-doc-links.sh              # 用户文档链接存活性探针
    ├── check-doc-references.py         # 文档反引号引用有效性检查
    ├── check-dod-claims.py             # 完成度用例声明校验与自动修正
    ├── check-test-collections.py       # 测试并发集合安全守卫
    ├── fetch-vosk-model.sh             # Vosk 端侧离线模型拉取脚本
    ├── render-images.py                # SVG 架构图转高分 PNG 脚本
    ├── scan-unwired.py                 # 未接线死代码/假保证机械扫描器
    ├── test-inventory.py               # 测试清单自动生成与同步脚本
    └── unwired-baseline.txt            # 未接线基线名单
```

---

## 4. 工程规范与红线

以下十条红线属于不可妥协的工程底线：

1. **绝对不硬编码密钥**：代码、常量、测试文件及构建配置文件中禁止包含任何真实 API 密钥。
2. **默认离线优先**：未主动配置云端供应商或后端地址时，原始音频数据严禁通过网络传输出设备。
3. **断网与错误可感知**：网络异常、密钥错误、模型加载中必须以明确的界面横幅通知用户，绝不静默失败。
4. **VAD 不等于结束**：严禁仅依赖静音检测触发回复，必须通过语义完整性及自适应时延进行 Turn 判断。
5. **并发安全集合**：测试与生产代码中用于异步回调收集的列表必须使用并发安全容器（如 `CopyOnWriteArrayList`）。
6. **不泄露用户隐私**：诊断信息（Diagnostics）和复制报告中只能包含统计计数与延迟，严禁打印儿童对话文本或 API 密钥。
7. **麦克风权限透明**：仅在进入聊天页面且用户主动发起对话时启动麦克风录音，禁止在后台静默拾音。
8. **16 KB 对齐兼容**：所有原生 C/C++ 动态链接库（.so）必须满足 Android 15+ 规定的 16 KB 页面对齐要求。
9. **Release 构建真实性**：发布包必须由合规的 release keystore 签名，R8 规则必须保留 Vosk JNA 绑定符号。
10. **文档诚实原则**：文档中的测试用例数、覆盖度、功能限制必须与实际代码保持一致，严禁手写假数据。

---

## 5. 参考 Backend 与 WebSocket 协议

### 5.1 通信架构

客户端与参考后端通过双向 WebSocket 连接交互。后端提供两种工作模式：
- **Mock 模式**：无需外部 API，内置模拟 ASR 与回复生成，用于端到端连通性与 UI 验证。
- **真实代理模式**：服务端挂载统一的 API Key，对外代理云端 ASR、LLM 与流式 TTS。

### 5.2 核心协议事件

| 方向 | 事件名 (`type`) | 作用说明 |
| --- | --- | --- |
| 客户端 → 服务端 | `session.start` | 启动会话，协商采样率与功能开关 |
| 客户端 → 服务端 | `audio.chunk` | 实时流式传输 16kHz PCM 音频切片 |
| 客户端 → 服务端 | `barge.in` | 客户端检测到儿童插话打断，通知服务端终止当前 TTS 推流 |
| 客户端 → 服务端 | `session.stop` | 主动结束当前聊天会话 |
| 服务端 → 客户端 | `session.started` | 会话建立确认，回传服务端配置与 mock 状态 |
| 服务端 → 客户端 | `asr.partial` | 流式临时识别文本更新 |
| 服务端 → 客户端 | `asr.final` | 确定句式的最终文本识别结果 |
| 服务端 → 客户端 | `turn.detected` | 服务端语义引擎判定的轮次边界事件 |
| 服务端 → 客户端 | `ai.response` | LLM 生成的完整或分块文本结果 |
| 服务端 → 客户端 | `tts.chunk` | 流式合成音频切片数据 |
| 服务端 → 客户端 | `error` | 结构化错误回告（带中文原因分类，不泄露密钥） |

---

## 6. Release 构建、签名与混淆验证

### 6.1 签名配置

正式签名信息读取根目录下已忽略的 `keystore.properties` 文件：

```properties
storeFile=/absolute/path/to/release.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

当该文件或环境变量缺省时，构建系统仍可正常输出调试包，并在终端明确警告缺少签名。

### 6.2 16 KB 页面对齐要求

Google Play 对 Android 15（API 35+）要求二进制库进行 16 KB 对齐。本项目通过升级锁定 `onnxruntime 1.22.0` 与 `vosk-android 0.3.75` 完美达成全动态库 16 KB 对齐：

```text
✓ 16384 B  libandroidx.graphics.path.so
✓ 16384 B  libdatastore_shared_counter.so
✓ 16384 B  libjnidispatch.so
✓ 16384 B  libonnxruntime.so
✓ 16384 B  libonnxruntime4j_jni.so
✓ 16384 B  libvosk.so
```

### 6.3 R8 混淆验证

Vosk 依赖 JNA 反射加载本地动态库。`app/proguard-rules.pro` 中显式配置了保护规则，确保类名与原生符号保持对应：

```bash
# 验证 mapping.txt 与 DEX 中的类保留情况
python3 -c "
with open('app/build/outputs/mapping/release/mapping.txt') as f:
    text = f.read()
assert 'org.vosk.LibVosk -> org.vosk.LibVosk:' in text
print('Vosk JNA 混淆保护通过')
"
```

---

## 7. 质量门禁与测试工具链

项目中提供了自动化脚本，全面固化在 `.github/workflows/ci.yml` 自动化流水线中：

```bash
# 1. 扫描「声明了但未接线」的死代码与假保证（对比 tools/unwired-baseline.txt）
python3 tools/scan-unwired.py --check

# 2. 检查测试用例中集合的并发安全性（防止 CI 偶发异常）
python3 tools/check-test-collections.py --check

# 3. 检查文档中反引号引用的测试、文件与命令真实存在
python3 tools/check-doc-references.py --check

# 4. 验证 Definition of Done 文档中的测试用例数字与代码严格一致
python3 tools/check-dod-claims.py

# 5. 校验配图 SVG 文本合规性（防止 Markdown 语法残留）
python3 tools/render-images.py --check

# 6. 从当前 JUnit XML 测试报告同步刷新测试清单
python3 tools/test-inventory.py --check
```
