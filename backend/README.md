# 参考 Backend

儿童 AI 语音聊天的自建后端（方案 §38 / §107）。

```text
Android 客户端  →  一个 WebSocket  →  本服务  →  ASR / LLM / TTS
```

**为什么需要它**（方案 §38 / §45）：不让 Android 直连多个 AI 服务。
换模型、换供应商、隐藏密钥、做日志、做限流、做成本控制 —— 全都在这一层完成，
客户端一行都不用改。

**红线**：供应商密钥**只在这里读环境变量**，绝不进 Android 客户端。

---

## 跑起来

```bash
cd backend
npm install
npm start
```

默认全部使用 **mock** Provider —— **不需要任何密钥、不需要联网**，
就能把整条链路完整跑通：

```text
session.started
speech.started
speech.partial "爸爸今天给我"
speech.final "爸爸今天给我买了一个奥特曼"
ai.thinking
ai.decision (question)
ai.response.delta "那他们说了什么呢？"
ai.response.done (question) "那他们说了什么呢？"
tts.started
tts.finished
```

上面这段是 `npm run smoke` 的真实输出（见下）。

### 让手机连上

```bash
./gradlew :app:assembleDebug -Pkidsai.serverUrl=ws://<你的局域网 IP>:8080/ws
```

健康检查：`curl http://<IP>:8080/health` 会返回当前启用的 Provider 名称 ——
**先确认这个再怀疑客户端**。

---

## 质量指标（方案 §58 / §59）

方案 §58 把 `false_turn_end_rate` 称为「比普通 ASR accuracy 更重要」的指标 ——
因为用户感知到的失败不是「字识别错了」，而是「我还没说完它就抢话了」。

客户端在**会话结束时**上报一次，服务端聚合，`GET /metrics` 查看：

```bash
curl http://127.0.0.1:8080/metrics
```

```json
{
  "sessions": 12,
  "turns": 96,
  "bargeIn": {
    "count": 7,
    "withinBudget": 6,
    "budgetUnknown": 0,
    "withinBudgetRate": 0.8571,
    "latencyMs": { "samples": 7, "avg": 38, "p50": 32, "p95": 88, "max": 120 }
  },
  "speechToResponse": {
    "latencyMs": { "samples": 84, "avg": 1240, "p50": 1100, "p95": 2100, "max": 3400 }
  },
  "falseTurnEnd": { "spokenTurns": 84, "interruptedTurns": 7, "rate": 0.0833 },
  "rejectedFields": []
}
```

⚠️ **`bargeIn` 的预算由客户端给**（上报里的 `bargeInBudgetMs`），后端**不假设任何数字** ——
它原来写死 `|| 300`，而客户端早已按真机反馈改过两次，于是「是否超预算」会被算错
（正常的打断被记成超预算，看板上出现**假告警**）。
现在上报里没有预算就**不判**，并记进 `budgetUnknown`：
```text
budgetUnknown 一直是 0  → 正常（客户端每次上报都带预算）
budgetUnknown 非 0      → 对面是老版本客户端，或者上报被谁裁过字段
```
「打断变慢了」和「客户端没报预算」在看板上必须能分开，否则那个比例没人敢信。

两个刻意的设计：

- **给分位数而不只给平均值。** §57 的延迟目标看的是尾部 ——
  「大部分时候很快」不等于体验好，只看平均值会把问题盖住。
- **`rejectedFields` 应该永远是空的。** 一旦这里出现东西，说明客户端往上报里
  加了白名单之外的内容，那多半意味着有人想把用户数据带出来。
  聚合器从类型层面就存不下这些字段（见下）。

### 隐私：聚合器只认白名单字段

指标上报是最容易顺手塞进用户内容的地方（「加个 `lastUserText` 方便排查」）。
所以 `src/metrics.js` 只读取一个**固定的数值字段白名单**，
其余字段连读都不读，并且会被记进 `rejectedFields` 暴露出来。

客户端那边同样：`WsCodec.metricsReport()` 是**逐字段构造** payload 的，
不是把整个对象序列化出去 —— 所以就算有人在 `SessionMetricsReport` 上加了字段，
也不会出现在网络上。这一条在两端都有测试钉住。

---

## 命令

| 命令 | 作用 |
| --- | --- |
| `npm start` | 起服务（全 mock） |
| `npm start -- --real` | 起服务，已配置的供应商用真实的，其余退回 mock |
| `npm test` | 105 个测试：协议契约、Provider 行为、会话编排、指标聚合、装配与降级 |
| `npm run smoke` | 需要服务已在跑。用真实 WebSocket 走完一整轮 |
| `npm run verify:asr` | **不需要服务、不需要密钥**。起一个本地假转写接口，端到端验证真实 ASR 这条路 |

### `npm run verify:asr` 验证的是什么

单元测试里的 `fetch` 是被替换掉的，它测不出「服务端真的把音频发对了」。
这个脚本用一个本地假转写接口顶替真实供应商，把整条链路真跑一遍，
并**解析出上传的 WAV 头**逐字段核对：

```text
✓ 配了 ASR_BASE_URL 后用的是真实 ASR，不是 mock
✓ speech.final 的文本来自转写接口
✓ 用的是 multipart 上传（转写接口的标准形态）
✓ 上传的是合法的 WAV 文件（不是裸 PCM）
✓ WAV 头里的采样率是客户端声明的 48000Hz，不是写死的 16000Hz
```

最后一条不是凑数。**WAV 头写错采样率时接口不会报错**，只会返回一段
毫不相干的文字 —— 从日志里完全看不出原因。这类「跑起来了但结果是错的」
才是接入真实供应商时最容易踩的坑。

---

## 三个 mock 为什么不是「随便返回点东西」

mock 的价值在于**让整条链路能被真实观察**，所以它们的行为本身也被测试钉住：

| Provider | 行为 | 为什么这样设计 |
| --- | --- | --- |
| `MockAsrProvider` | 按能量判断：低于阈值**不出文本**；够能量则从脚本里取下一句 | 「静音/噪音不该触发识别」是真实行为，不覆盖的话联调时会看到一个自言自语的 AI |
| `MockLlmProvider` | 规则版 Response Decision：提问→回答、讲故事→追问、每第 4 轮→**沉默** | 沉默也是正确的回应（方案 §27），必须能被演示出来 |
| `MockTtsProvider` | 生成**时长真实**的柔和提示音（每字 90ms，随语速缩放） | 静音没法验证「AI 到底有没有开口」，也听不出打断是否及时 |

`MockTtsProvider` 输出的是明显合成的声音，但**时长是真的** ——
所以 barge-in 的时序、播放有没有被截断，都能真的观察到。

---

## 接真实模型

### ASR —— 先接这个

**没有 ASR 就没有对话**：孩子说的话根本进不来，后面的 LLM 再强也没用。
所以 ASR **不依赖 `--real`**，只要配了就用真的：

```bash
cd backend
ASR_PROVIDER=siliconflow ASR_API_KEY=sk-... npm start
```

| 变量 | 说明 |
| --- | --- |
| `ASR_PROVIDER` | `openai` / `siliconflow` / `groq` / `custom` |
| `ASR_BASE_URL` | 覆盖 endpoint。`custom` 必填 |
| `ASR_API_KEY` | 没给时会退回用 `LLM_API_KEY`（同一家的情形很常见） |
| `ASR_MODEL` | 覆盖默认模型 |
| `ASR_LANGUAGE` | 默认 `zh` |

`custom` 这一类**不需要密钥**（自建 faster-whisper-server 等），
对儿童产品来说这是最干净的选项：音频不出局域网。

```bash
ASR_PROVIDER=custom ASR_BASE_URL=http://127.0.0.1:8000/v1/audio/transcriptions npm start
```

实现是 `OpenAiCompatibleAsrProvider`，它处理了一个真实存在的错配：

```text
客户端上行的是【流式 PCM】        转写接口要的是【完整音频文件】
```

于是做了两层适配 —— 说话过程中每 1500ms 把「到目前为止的音频」送去转写一次
（结果作为 partial 下发，孩子能看到自己的话在屏幕上长出来），说完之后再送一次完整的
（作为 final）。中途转写是尽力而为，失败不影响最终结果。

另外有两道**本地**过滤，不是省事，是必须的：

1. **静音不送** —— 转写模型对静音输入经常「编」出内容，AI 会开始自言自语；
2. **短于 300ms 不送** —— 转不出有意义的东西，纯浪费一次请求。

### LLM / TTS

```bash
LLM_PROVIDER=deepseek LLM_API_KEY=sk-... npm start -- --real
```

可用供应商：`curl http://127.0.0.1:8080/catalog`（LLM 与 ASR 分开列）

| provider | endpoint |
| --- | --- |
| `deepseek` | api.deepseek.com |
| `siliconflow` | api.siliconflow.cn |
| `moonshot` / `zhipu` / `qwen` | 对应厂商 |
| `openai` / `groq` / `openrouter` | 对应厂商 |
| `custom` | 自建 / Ollama / LM Studio / vLLM / LiteLLM |

绝大多数国产与国际大模型都提供 **OpenAI 兼容接口**，所以一种协议覆盖全部 ——
换供应商只改环境变量，不改代码。

`custom` 这一类**不需要密钥**（本地推理），是最干净的选项：数据不出局域网。

### 降级必须看得见

没配好时，后端启动会直接把原因打出来，`/health` 里也有：

```
⚠️  降级项：
    · ASR 降级为 mock（AI 会答非所问，因为它听到的是固定台词）：自定义 ASR 需要设置 ASR_BASE_URL
    · 未加 --real，LLM/TTS 使用 mock（离线可跑，但不是真 AI）
```

**ASR 的降级排在最前面**，因为它是「AI 没反应」的根因。
「为什么没用真模型」如果只能靠猜，排查成本会非常高，
而且很容易被误判成「代码有问题」。

原因文案会区分**「没配」和「配了但缺东西」**，因为这两种情况的排查方向完全不同：

```
自定义 ASR 需要设置 ASR_BASE_URL          ← 我忘了配
缺少 ASR_API_KEY（密钥只放在服务端…）      ← 我配了但变量名写错了
```

## 部署到云服务器

客户端在正式版里**只能连 `wss://`**：明文 `ws://` 会被 Android 系统拦掉
（API 28 起默认禁止明文流量），而报错只在 logcat 里 ——
界面上的表现是「一切正常，但孩子说话一个字都不出现」。

所以公网部署需要 TLS。`Dockerfile` + `docker-compose.yml` + `Caddyfile`
就是为这件事准备的，Caddy 会自动申请并续期 Let's Encrypt 证书。

```bash
# 在服务器上（先把域名 A 记录指过来）
export KIDSAI_DOMAIN=kids-api.example.com
export ASR_PROVIDER=siliconflow ASR_API_KEY=sk-...
export LLM_PROVIDER=deepseek     LLM_API_KEY=sk-...
docker-compose up -d

# 先确认后端是好的，再怀疑客户端
curl https://$KIDSAI_DOMAIN/health
```

`/health` 返回里的 `degradations` 为空，说明所有供应商都配好了。
然后构建 APK 时注入：

```bash
./gradlew :app:assembleRelease -Pkidsai.serverUrl=wss://kids-api.example.com/ws
```

几个刻意的设计：

- **后端不对外暴露 8080**，只有 Caddy 能访问它。直接暴露会让
  「绕过 TLS 用明文连」成为可能。
- **Caddy 只代理 `/ws`、`/health`、`/metrics`、`/catalog`**，其余一律 404 ——
  放开成通用代理会让它变成一个开放的转发器。
- **容器以非 root 运行**。这个进程持有 API 密钥，跑在 root 下没有必要。
- **密钥通过环境变量传**，不进镜像、不进 APK（方案 §45）。
  生产环境建议换成 Docker secrets 或云厂商的密钥管理服务。

> ⚠️ **这份容器配置没有在开发环境里实际构建过** —— 本机的 Docker 引擎没起来。
> 已做的校验：`docker-compose config` 通过、YAML 合法、Dockerfile 引用的文件都存在、
> Caddyfile 花括号配平。**首次部署时请留意构建输出**，不要假定它一次就能跑。

### 云服务器的另外两条路

不想用容器的话：

1. **直接跑 Node** + 一个反向代理（nginx / Caddy 都行），
   代理配置照抄 `Caddyfile` 里那几条 `reverse_proxy`。
   记得用 systemd 或 pm2 做开机自启与崩溃重启。
2. **托管平台**（Render / Fly.io / Railway 之类）通常自带 HTTPS 域名，
   把 `ASR_*` / `LLM_*` 环境变量配上，健康检查指向 `/health` 即可。

三条路都要注意同一件事：**`/health` 里的 `degradations` 必须是空的**，
否则客户端那边就是「连上了但没反应」。

## 接真实供应商

通过环境变量切换，密钥只留在服务端：

```bash
ASR_PROVIDER=groq ASR_API_KEY=sk-... \
LLM_PROVIDER=deepseek LLM_API_KEY=sk-... \
TTS_API_KEY=... TTS_ENDPOINT=https://.../tts \
npm start -- --real
```

已提供的接入点：

- `OpenAiCompatibleAsrProvider` —— OpenAI 兼容的 `POST {base}/audio/transcriptions`
- `OpenAiCompatibleLlmProvider` —— OpenAI 兼容的 chat completions，要求返回 JSON
- `HttpPcmTtsProvider` —— 期望上游返回**裸 PCM**

TTS 这条**未经真实联调验证**（没有可用密钥）。接的时候注意两点：

1. **多数云端 TTS 返回 MP3/OGG，而客户端只吃裸 PCM。**
   解码 + 重采样请在**这一层**做，不要丢给客户端 —— 那会让 Android 侧多背一个解码库。
2. LLM 必须返回结构化 JSON（方案 §29）。客户端解析不出来会保守地当作 `silent`，
   所以宁可返回 `silent` 也不要返回半成品。

### 接别的 ASR 供应商

实现 `AsrProvider` 的四个方法即可，会话编排不用动：

```text
openSession(sessionId, hooks)     hooks.onPartial 是本会话的中间结果出口
closeSession(sessionId)
beginUtterance(sessionId, format) format 来自客户端的 audio.start
pushAudio(sessionId, pcm)         同步返回，绝不能堵住音频管道
endUtterance(sessionId)           async，返回 Transcript | null
```

三个容易写错的地方，都在 `test/asr-openai.test.js` 里被钉住了：

- **`onPartial` 必须按会话注册**，不能放在构造函数上。
  一个 provider 实例同时服务多条连接，全局回调会把 A 说的话显示到 B 的屏幕上，
  而且是**静默**发生的 —— 两边都不报错，只是内容对不上。
- **`beginUtterance` 不能把回调丢掉**，否则第二段话开始就没有中间结果了。
- **用客户端声明的采样率**（`beginUtterance` 的 `format`），不要写死 16000。


---

## 服务端**不做**什么

这一条比「做什么」更重要：

```text
孩子说完没有   → 客户端 TurnDetector 决定（方案 §2.1）
要不要回复     → LLM Provider 决定（方案 §27）
安全过滤       → 客户端 SafetyFilter 决定（方案 §53）
```

服务端**不重复**做安全过滤，也**不试图判断 turn 边界**。
把「什么时候该 AI 开口」这个核心判断分裂到两个地方，结果是两边都改不动 ——
而这恰恰是这个产品唯一真正的竞争力（方案 §109）。

---

## 协议

与客户端的 `network/MessageProtocol.kt` **一一对应**。
字段名集中写在 `src/protocol.js`，并用 `test/protocol.test.js` 逐字段钉死 ——
因为客户端解析不出来只会把消息当作脏数据丢掉，**不会报错**：
写错字段名的表现是「AI 突然不说话了」，而不是任何异常。

### 客户端 → 服务端

| type | 说明 |
| --- | --- |
| `session.start` / `session.stop` | 会话起止 |
| `audio.start` | 一段话开始（含采样率等格式信息） |
| *（Binary Frame）* | 裸 PCM，16-bit 小端 mono |
| `audio.end` | 一段话结束 |
| `turn.completed` | 客户端已判定「孩子说完了」，请求决策 |
| `tts.request` | 请求合成 |
| `tts.stop` | 停止下发（barge-in 时发） |

### 服务端 → 客户端

| type | 说明 |
| --- | --- |
| `session.started` / `session.stopped` | — |
| `speech.started` | **一定先于** partial / final |
| `speech.partial` / `speech.final` | 中间结果 / 一段识别结束 |
| `ai.thinking` | 可选 |
| `ai.decision` | 打算怎么回（只有 action） |
| `ai.response.delta` | 流式片段 |
| `ai.response.done` | 这一轮生成结束 |
| *（Binary Frame）* | TTS 音频 |
| `tts.started` / `tts.finished` | — |
| `error` | 可恢复错误 |

### 对方案 §39 的两处刻意偏离

§39 给了一份事件类型清单，但清单里的三项**这里刻意不实现**。
理由都写进了 `src/protocol.js` 的注释，并且**有测试钉住** ——
只写注释的话，将来有人「顺手补上」不会有任何东西报警。

**1. `audio.chunk` / `tts.chunk` 不做**

§39 把它们列成 JSON 事件，但紧接着的 **§40 明确否决了**：
「实际生产环境建议用 Binary WebSocket Frame 发送 PCM」，
并写了「不要把 PCM Base64 后塞进 JSON」。

所以音频在两个方向上都走 Binary Frame。这两个常量**保留在代码里**，
但用途是让测试能写下「我们绝不用 JSON 传音频」这句断言 ——
用裸字符串写那句断言，就没人知道它守的是哪条设计决定。

**2. `turn.waiting` 不做**

它的语义是「我还没说完，你先别急」，而那正是「什么时候该 AI 开口」
这个判断的一部分 —— 方案 §2.1 把这件事**整个**放在客户端，
服务端不参与（§107：服务端不试图判断 turn 边界）。

一旦服务端开始接收 turn 状态，这个核心判断就被分裂到两个地方，
结果是两边都改不动（§109 说这才是产品真正的竞争力）。

### `tts.stop` 是联调时补上的

写这个后端时发现的一个真实协议缺口：

> barge-in 时客户端只停了**本地**播放，服务端并不知道，还会继续把剩下的音频帧发过来。
> 那些残留帧会被**下一轮**的合成流程收走 —— 孩子会听到上一句话的尾巴，
> 而且很难判断是从哪来的。

现在客户端在被打断时会补发 `tts.stop`，服务端收到就立刻停止下发。
服务端另外做了两道保险：**收到 `audio.start`（孩子开口）** 与
**收到新的 `tts.request`** 时也会顶掉正在下发的旧音频。

---

## 目录

```text
src/
  protocol.js          线协议（与客户端 MessageProtocol.kt 一一对应）
  session.js           一条连接一个会话，只做编排不做判断
  server.js            WebSocket 服务
  index.js             入口：按配置装配 Provider
  metrics.js           质量指标聚合（只认白名单数值字段）
  providers/
    catalog.js         供应商目录 + 环境变量解析（LLM 与 ASR 各一份）
    asr.js             AsrProvider + MockAsrProvider + OpenAI 兼容转写
    wav.js             裸 PCM → WAV（纯函数）+ 静音检测
    llm.js             LlmProvider + MockLlmProvider + OpenAI 兼容接入点
    tts.js             TtsProvider + MockTtsProvider + HTTP PCM 接入点
scripts/
  smoke.js             真实 WebSocket 的协议冒烟测试
  verify-asr.js        用本地假转写接口端到端验证真实 ASR（不需要密钥）
test/
  protocol.test.js     字段名契约
  providers.test.js    mock 行为
  asr-openai.test.js   真实 ASR：WAV 头、静音过滤、跨会话隔离、过期结果
  assembly.test.js     供应商解析 + 装配 + 降级报告
  session.test.js      会话编排 + barge-in + 异步识别的时序
  metrics.test.js      指标聚合与隐私白名单
Dockerfile             容器镜像（非 root、带健康检查）
docker-compose.yml     后端 + Caddy（自动 HTTPS）一键部署
Caddyfile              wss:// 反向代理配置
```
