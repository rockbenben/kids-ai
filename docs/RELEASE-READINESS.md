# 发布前检查

> 检查日期：2026-09-21 ｜ 目标：首次发布（Google Play）
>
> **结论：三个阻断项已全部处理完毕。** 剩下的只有「必须在真机上确认」的那几项。

---

## 一、阻断项：已全部解决 ✅

### ① 没有 release 签名 → **已解决**

已生成 `release.jks`（4096 位 RSA，有效期 30 年）与 `keystore.properties`，
两个都在 `.gitignore` 里（用 `git check-ignore` 验过，不是只看文件）。

验证结果：

```text
app/build/outputs/bundle/release/app-release.aab          112.2 MB   jarsigner 验证通过
app/build/outputs/apk/release/app-arm64-v8a-release.apk    54.8 MB   apksigner 验证通过
app/build/outputs/apk/release/app-armeabi-v7a-release.apk  54.3 MB   apksigner 验证通过
app/build/outputs/apk/release/app-x86_64-release.apk       55.9 MB   apksigner 验证通过
```

> 🔴 **请立刻做一件事：把 `release.jks` 和 `keystore.properties` 备份到别的地方。**
> 同一个包名的更新**必须用同一个密钥签名**，丢了就再也发不了更新。
> 建议存进密码管理器，或复制到一个离线介质上。

### ② native 库不是 16 KB 对齐 → **已解决**（升 onnxruntime 1.20.0 → 1.22.0）

**先确认了它确实是硬要求**：Google Play 官方规则 —— 自 **2025-11-01** 起，
提交到 Play 且 targetSdk ≥ 35 的应用必须支持 16 KB 页。本项目 `targetSdk = 37`。

**然后逐版实测**（下载各版本 AAR，直接读 ELF program header 与二进制 manifest）：

| 版本 | AAR 体积 | `libonnxruntime4j_jni.so` 对齐 | telemetry | 桌面原生库能在 Windows 加载 |
| --- | --- | --- | --- | --- |
| 1.20.0 | 26.6 MB | ✗ 4096 B | 无 | ✅ |
| 1.21.0 | 27.9 MB | ✗ 4096 B | 无 | ❌ |
| **1.22.0** | **27.2 MB** | **✅ 16384 B** | **无** | ❌ 缺新版 MSVC 运行时 |
| 1.30.0 | 50.6 MB | ✅ 16384 B | **有**（读 `ANDROID_ID`） | ❌ |

⇒ **1.22.0 是唯一同时满足「16 KB 对齐」与「无 telemetry」的版本**，只比原来大 0.6 MB。

⚠️ 顺带更正了 `THIRD-PARTY-NOTICES.md` 里那张表：它写着「1.21.0 ~ 1.26.0 有 telemetry」，
**实测 1.21.0 与 1.22.0 都没有** —— 那两行是外推的，没有逐版验过。

**验证升级真的修好了**（读**产物**里的 .so，不是中间产物）：

```text
✓ 16384 B  libandroidx.graphics.path.so
✓ 16384 B  libdatastore_shared_counter.so
✓ 16384 B  libjnidispatch.so
✓ 16384 B  libonnxruntime.so
✓ 16384 B  libonnxruntime4j_jni.so      ← 原来是 4096 B
✓ 16384 B  libvosk.so
```

**代价（如实记下）**：1.22.0 的桌面版原生库在 Windows 上要新版 MSVC 运行时，
所以 `SileroVadModelTest`（10 条真模型推理测试）**在本机会 skip**，带明确原因：

```text
桌面版 onnxruntime 的原生库加载不了（Windows 缺新版 MSVC 运行时）——
这组测试在本机跑不了，CI（Linux）上会真跑。
```

**证据没有丢**：CI 跑在 `ubuntu-latest`，那边能加载。
并且加了守卫 `nativeMustWorkOnCi()`：**CI 上加载不了就直接红，不允许跳过** ——
静默跳过等于把证据换成一句「没跑」，而这个项目最怕那种「看起来绿、其实什么都没验」的状态。

### ③ 没有隐私政策 → **已起草**

[`docs/PRIVACY.md`](PRIVACY.md)。内容全部从代码里的事实推导，没有编：
不收集、默认离线、密钥本机加密存、诊断信息不含用户内容、儿童专项承诺。

⚠️ **发布前要改两处**：① 「联系我们」那一节的仓库地址与邮箱；
② 把这份文件发布到一个公开 URL，填进 Play 后台。

---

## 二、本次新发现的一个阻断（也已修）

**ABI 拆分与 AAB 不能同时开** —— 而 Play 要的正是 AAB。原来 `bundleRelease` **直接构建失败**：

```text
Execution failed for task ':app:buildReleasePreBundle'
  > Multiple shrunk-resources files found in directory '…/minifyReleaseWithR8':
    [arm64-v8a, armeabi-v7a, x86_64]
    Please disable building multiple APKs when building an Android app bundle.
```

`app/build.gradle.kts` 的注释里其实**早就写着**「上架时改用 AAB，那时可以把这个配置去掉」——
但没做成自动的。现在按当前任务自动判断：

```text
./gradlew :app:assembleRelease   → 三个按 ABI 拆分的 APK（直装 / GitHub Release）
./gradlew :app:bundleRelease     → 一个 AAB（Play 要的形态）
```

⚠️ **这条是我自己的报告先写错的**：第一版发布步骤里写了 `bundleRelease`，
却**没有跑过它**。一跑就发现构建失败。
⇒ **写在文档里的命令，必须至少跑一次。**

---

## 二·五、⚠️ 这个仓库**不自足** —— 发布前必须知道

**端侧识别模型不在 git 里**：

```text
app/src/main/assets/vosk/vosk-model-small-cn-0.22.zip    43.9 MB
  ← 在磁盘上 ✓，但被 .gitignore:57 挡住 ✗ —— git 看不见它
  ← git ls-files / git ls-tree 里只有 silero_vad.onnx
```

这是**有意**的（44MB 二进制不该进 git，每次 clone 都会变慢），
用 `./tools/fetch-vosk-model.sh` 取 —— 脚本里有下载地址，也支持设镜像。

⇒ **两条推论**：

1. **`git clone` 出来的仓库不是能发布的状态** —— 必须再跑一次那个脚本。
2. **这台机器上的项目是完整的**（模型在 ✓、能构建 ✓、能出包 ✓），
   但**它只靠文件系统保证，不靠 git 保证**。所以模型要单独备份 ——
   项目历史上**丢过一次**（09-17 那次 git 事故，被 gitignore 的东西恢复不了）。

### 新增的强制开关：`-Pkidsai.requireDeviceModel=true`

原来缺模型时构建**只警告、不失败** ⇒ 可以构建并发布一个
**「本机识别永远不可用」的 APK**，而本机识别是**默认路径**（不需要任何配置）。
装到设备上的表现是「孩子说话一个字都没有」，用户只会以为自己配错了。

现在有了和 `-Pkidsai.requireServerUrl` 同款的开关，发版时打开它：

```bash
./gradlew :app:bundleRelease -Pkidsai.requireDeviceModel=true
# 缺模型 → BUILD FAILED，并告诉你先跑 ./tools/fetch-vosk-model.sh
```

**自检过两个方向**：藏起模型 + 带开关 → `BUILD FAILED` ✓；
模型在 + 带开关 → `BUILD SUCCESSFUL` ✓。

---

## 三、发布前必须在真机上确认

`DEFINITION-OF-DONE.md` 里有 **7 项 🟡**，全是「需要真机、本环境给不了证据」的：
App 能否启动 / 权限流程 / AudioRecord / 内存泄漏 / 前台服务 / Android 12+ / Android 14+。

**其中一项要单独拎出来**：

> ⚠️ **端侧识别（默认路径）在真机上的最后一次实测结果是「一个字都没有」。**
> 根因是模型压缩包多了一层目录（`locateModelDir` 那件事），**已经修了，
> 但修完之后没有再上过真机**。
>
> 而它是**默认的识别路径** —— 也就是说：**装上去开箱即用那条路，现在没有真机证据。**

请照 `docs/REAL-DEVICE-CHECKLIST.md` 走一遍，至少确认：
**不填任何密钥、不搭后端，说一句话屏幕上能出字。**

另外两项是已知且**有意**的缺口（不是缺陷）：

- **启动失败是静默的**（四条失败路径里三条用户看不到，理由见 DoD）
- **无明显爆音**：需要真实音频输出设备才能判断，Robolectric 给的是假音频层

---

## 四、已经就绪的（核过了，不用再动）

| 项 | 状态 |
| --- | --- |
| 包名 | ✅ `io.github.rockbenben.kidsai`（不是 `com.example.*`） |
| release 签名 | ✅ AAB 与三个 APK 都已签名 |
| 16 KB 对齐 | ✅ 六个 native 库全部 16384 B |
| 权限 | ✅ 只有 6 个，每个都有用途 |
| R8 keep 规则 | ✅ 用 `mapping.txt` 验证过类没被裁 |
| 明文流量 | ✅ release 拒绝 `ws://`，debug 放开（局域网联调用） |
| 密钥不进包 | ✅ 仓库、构建配置、资源里都没有 |
| 诊断报告不含用户内容 | ✅ 有 n-gram 判据的测试守着 |
| 自适应图标 | ✅ `mipmap-anydpi-v26` |
| 端侧模型随包 | ✅ 41.9 MB，结构有测试验真实 assets |
| 六个自动检查 | ✅ 未接线 / DoD 声称 / 测试清单 / 测试集合 / 文档引用 / 配图卫生 |
| 测试 | ✅ 1180 条：通过 1170 / 跳过 10（CI 上必跑）/ 失败 0；后端 117 条全绿 |
| **产物内容**（实测） | ✅ APK 里含 `assets/vosk/vosk-model-small-cn-0.22.zip` 41.9 MB、`libvosk.so` 9.6 MB、`libonnxruntime.so` 17.4 MB、`silero_vad.onnx` 2.2 MB；签名 `CN=rockbenben, O=kidsai`；包名与版本正确 |
| **从零构建**（不依赖 git） | ✅ 清空 `app/build/` 后全量构建通过：1180 条测试 + lint + release 包 |

---

## 四·五、`release-artifacts/<版本>/` 里有什么，哪个传哪

```text
app-release.aab            101.7M   → **传 Google Play**（Play 要的就是 AAB）
mapping.txt                 42.2M   → **传 Play 用于解混淆**（Play Console 里有这一项）
native-debug-symbols.zip    13.5M   → **传 Play 用于解 native 崩溃栈**
app-<abi>-release.apk ×3     166M   → 自己装 / GitHub Release（Play 不需要）
vosk-model-small-cn-0.22.zip 41.9M  → 不在 git 里，构建前要靠它（单独备份！）
```

⚠️ 这个目录**被 gitignore**（体积大）。所以它和 `release.jks` 一样，
**必须自己单独备份** —— 它们都不在仓库里。

## 五、发布步骤

```bash
# 1) 出 AAB（Play 要的是 AAB，不是 APK）
#    ⚠️ 带上 requireDeviceModel —— 见下面第三节
./gradlew :app:bundleRelease -Pkidsai.requireDeviceModel=true
#    → app/build/outputs/bundle/release/app-release.aab

# 2) 出 APK（自己装 / GitHub Release 用；Play 不需要）
./gradlew :app:assembleRelease -Pkidsai.requireDeviceModel=true
#    → app/build/outputs/apk/release/app-arm64-v8a-release.apk  等三个

# 3) 真机自测（照 docs/REAL-DEVICE-CHECKLIST.md 走一遍）
adb install -r app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

**发布前最后两件小事**：

1. **版本号**：现在是 `versionCode = 1` / `versionName = "0.1.0"`。
   首次上架 `0.1.0` 没问题；但如果是给家庭用的正式版，建议直接起 `1.0.0`
   （`0.x` 在商店里会被理解成「还没做完」）。
2. **`docs/PRIVACY.md` 里那两处占位符**（仓库地址、邮箱）要填上，
   并把政策发布到一个公开 URL。
