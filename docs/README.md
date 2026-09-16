# 文档导航 · AI 小伙伴

本项目包含完整的工程实现、设计方案、深度复盘与发布检查文档。各文档定位如下：

---

## 快速导航

| 文档 | 受众 | 核心内容 |
| --- | --- | --- |
| [DEVELOPMENT.md](DEVELOPMENT.md) | 开发者 | 架构设计、数据流向、构建命令、WebSocket 协议、Release 混淆与门禁工具 |
| [ANDROID-TECHNICAL-SPEC.md](ANDROID-TECHNICAL-SPEC.md) | 架构师 / 开发者 | 原始产品技术方案与各阶段（Phase 1~10）详细设计 |
| [DEFINITION-OF-DONE.md](DEFINITION-OF-DONE.md) | 测试 / 维护者 | 方案 §105 完成度逐项对照表，每一条均锚定自动化测试用例 |
| [CODE-REVIEW.md](CODE-REVIEW.md) | 开发者 | 方案 §104 专项代码审查报告与并发线程安全缺陷排查记录 |
| [REAL-DEVICE-CHECKLIST.md](REAL-DEVICE-CHECKLIST.md) | 测试人员 | 方案 §110 场景 A~J 真机手工验收标准与验收判据 |
| [RELEASE-READINESS.md](RELEASE-READINESS.md) | 发版负责人 | 生产签名、16 KB 页面对齐实测、Google Play AAB 兼容性检查 |
| [ENGINEERING-DETAILS.md](ENGINEERING-DETAILS.md) | 工程师 | 深度工程复盘：为什么「测试全绿，功能却是坏的」，七种静默失败分析 |
| [EXPERIENCE-BLOG.md](EXPERIENCE-BLOG.md) | 公开读者 | 思考与博客：做 AI 语音对话的四条技术路径对比及各自代价 |
| [PRIVACY.md](PRIVACY.md) | 用户 / 审查员 | 隐私政策：默认离线识别、音频不出设备承诺、权限说明 |
| [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) | 合规 / 审计 | 第三方开源库清单（Vosk、ONNX Runtime 等）、许可证与模型说明 |
| [DEV-ENVIRONMENT.md](DEV-ENVIRONMENT.md) | 开发者 | 开发环境排坑记录：Gradle/AGP 构建重试、模拟器与路径格式 |
| [GIT-HISTORY-LOSS.md](GIT-HISTORY-LOSS.md) | 仓库维护者 | Git 历史丢失事故复盘与仓库备份恢复守则 |

---

## 核心设计与数据流图示

- [01-how-it-works.png](images/01-how-it-works.png)：一句「恐龙有多大？」要走过的五步链路图示。
- [02-four-paths.png](images/02-four-paths.png)：语音对话四条技术路径的架构与代价对比。
- [03-four-reasons.png](images/03-four-reasons.png)：同一句「AI 没反应」背后的四种完全不同根因。
- [04-interrupting.png](images/04-interrupting.png)：机械静音判定与语义 TurnDetector 的体验差异。
- [05-barge-in-timing.png](images/05-barge-in-timing.png)：Barge-in 打断判定时机与误触防护机制。
