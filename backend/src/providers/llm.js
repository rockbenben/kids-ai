/**
 * LLM Provider（方案 §25 / §26 / §27 / §28 / §29）。
 *
 * 这一层只负责一件事：**决定 AI 要不要开口、开口说什么**。
 * 它不负责判断孩子说完了没有 —— 那是客户端 TurnDetector 的职责（方案 §2.1）。
 *
 * 输出必须是结构化 JSON（方案 §29）：
 * ```json
 * { "action": "question", "text": "后来呢？", "emotion": "curious",
 *   "should_continue_listening": true }
 * ```
 * 客户端解析不出来会保守地当作 `silent`，所以宁可返回 silent 也不要返回半成品。
 */

import { ResponseAction } from '../protocol.js';
import { resolveLlmProvider } from './catalog.js';

export class LlmDecision {
  constructor(action, text = '', emotion = undefined, shouldContinueListening = true) {
    this.action = action;
    this.text = text;
    this.emotion = emotion;
    this.shouldContinueListening = shouldContinueListening;
  }

  toJSON() {
    return {
      action: this.action,
      text: this.text,
      emotion: this.emotion,
      should_continue_listening: this.shouldContinueListening,
    };
  }
}

export class LlmProvider {
  get name() {
    return 'base';
  }

  /**
   * @param {{ systemPrompt: string, userPrompt: string, turnId: number }} request
   * @returns {Promise<LlmDecision>}
   */
  async decide(_request) {
    return new LlmDecision(ResponseAction.SILENT);
  }
}

const QUESTION_MARKERS = ['为什么', '怎么', '什么', '哪', '谁', '几点', '多少', '吗', '呢'];
const HAPPY_MARKERS = ['开心', '高兴', '好玩', '喜欢', '棒'];

/** 孩子是在问问题，还是在讲事情？ */
export function isQuestion(text) {
  return QUESTION_MARKERS.some((marker) => text.includes(marker));
}

/**
 * 离线用的假 LLM（方案 §99 要求 12）。
 *
 * 它**不是**大模型，而是一套规则，实现方案 §27 的四种决策：
 * ```text
 * silent       孩子自言自语、或者上下文没有继续交流的必要 → 保持沉默
 * backchannel  「嗯嗯。」「哦～」
 * question     「后来呢？」—— 让孩子继续说
 * response     真正需要解释、回答问题时才用
 * ```
 *
 * 为什么要有它：让整条链路在没有密钥、没有网络的情况下也能被完整观察，
 * 而且**行为确定**，可以拿来做端到端验收。
 *
 * 两条刻意保留的规则：
 * - **不是每句话都该回**（§27）：每第 4 轮返回 silent；
 * - **回复要短**（§99 要求 7）：超过 80 字会被客户端裁掉，不如一开始就写短。
 */
export class MockLlmProvider extends LlmProvider {
  constructor(options = {}) {
    super();
    /** 每第 N 轮选择沉默。设为 0 表示永不沉默。 */
    this.silentEvery = options.silentEvery ?? 4;
    this.turns = 0;
  }

  get name() {
    return 'mock';
  }

  async decide({ userPrompt = '' } = {}) {
    const text = String(userPrompt).trim();
    if (text.length === 0) {
      return new LlmDecision(ResponseAction.SILENT);
    }

    this.turns++;
    const index = this.turns;

    // 孩子问问题 → 认真回答（§110 场景 G）
    if (isQuestion(text)) {
      return new LlmDecision(ResponseAction.RESPONSE, this.answer(text), 'happy');
    }

    // 不是每句话都该回（§27 / §110 场景 H）
    if (this.silentEvery > 0 && index % this.silentEvery === 0) {
      return new LlmDecision(ResponseAction.SILENT);
    }

    // 很短的一句多半是回应，接一句短反馈就够了
    if (text.length <= 8) {
      return new LlmDecision(ResponseAction.BACKCHANNEL, '嗯嗯，我在听。', 'warm');
    }

    // 孩子讲得兴起 → 追问，让他继续说（§110 场景 E）
    return new LlmDecision(ResponseAction.QUESTION, this.followUp(text), 'curious');
  }

  answer(text) {
    if (text.includes('为什么')) return '这个问题真有意思。我们一起想想，也许是因为光跑得比别的颜色快呢。';
    if (text.includes('什么')) return '这个我知道一点点，我们一起看看好不好？';
    if (text.includes('怎么')) return '我们可以先试一小步，看看会发生什么。';
    return '嗯，这个问题我也想和你一起找答案。';
  }

  followUp(text) {
    if (HAPPY_MARKERS.some((marker) => text.includes(marker))) {
      return '听起来你很开心呀，后来呢？';
    }
    if (text.includes('老师')) return '老师是怎么说的呀？';
    if (text.includes('妈妈') || text.includes('爸爸')) {
      return '那他们说了什么呢？';
    }
    return '然后呢？我想听你继续说。';
  }
}

/**
 * 真实 LLM 的接入点（OpenAI 兼容）。
 *
 * **密钥只在这里读，绝不进 Android 客户端**（方案 §45）。
 *
 * 供应商由 `LLM_PROVIDER` 环境变量选择，可选项见 `providers/catalog.js`。
 * 绝大多数国产/国际大模型都提供 OpenAI 兼容接口，所以一种协议就够用 ——
 * 换供应商只改环境变量，不改代码。
 *
 * 未配置时 `available` 为 false，装配时会自动退回 mock，
 * 并把**具体原因**带上（见 [unavailableReason]）—— 「为什么没用真模型」
 * 必须是能直接看到的，否则只能靠猜。
 */
export class OpenAiCompatibleLlmProvider extends LlmProvider {
  constructor(options = {}) {
    super();
    const resolved = resolveLlmProvider(options.env ?? process.env);
    this.provider = resolved.provider;
    this.label = resolved.label;
    this.endpoint = resolved.endpoint;
    this.model = resolved.model;
    this.apiKey = resolved.apiKey;
    this.available = resolved.available;
    this.unavailableReason = resolved.reason;
    this.timeoutMs = options.timeoutMs ?? 6000;
  }

  get name() {
    return this.available ? `${this.provider}:${this.model}` : `unavailable:${this.provider}`;
  }

  async decide({ systemPrompt, userPrompt }) {
    if (!this.available) throw new Error(this.unavailableReason ?? 'LLM 未配置');

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      const headers = { 'content-type': 'application/json' };
      if (this.apiKey) headers.authorization = `Bearer ${this.apiKey}`;

      const response = await fetch(this.endpoint, {
        method: 'POST',
        headers,
        body: JSON.stringify({
          model: this.model,
          temperature: 0.7,
          max_tokens: 200,
          response_format: { type: 'json_object' },
          messages: [
            { role: 'system', content: systemPrompt },
            { role: 'user', content: userPrompt },
          ],
        }),
        signal: controller.signal,
      });

      if (!response.ok) {
        const body = await response.text().catch(() => '');
        // ⚠️ 上游的响应体**不能进 `message`** —— 它会被 `session.js` 原样发给客户端，
        // 而那条消息在客户端会进**降级横幅 → 「复制诊断信息」**，
        // 那份报告是用户要**贴出去**的（客户端方案 §55 / §56）。
        //
        // 而上游的错误体里**经常有密钥回显**：OpenAI 的 401 就是
        // 「Incorrect API key provided: sk-…」。所以：
        // ```text
        // message          → 过线（给用户看）  只留状态码，不含任何上游内容
        // error.upstreamBody → 只给日志（调用处会打出来）
        // ```
        // 客户端那边早就想到这一层了（`DirectOpenAiLlmProvider.failure()` 的注释
        // 写着「报错里可能带密钥回显」，而且那条消息只进日志）—— **后端漏了同一件事**，
        // 而后端这条更要紧：它会**过线**到用户眼前。
        const error = new Error(`上游模型服务返回 HTTP ${response.status}`);
        error.upstreamBody = body.slice(0, 200);
        throw error;
      }

      const body = await response.json();
      const content = body?.choices?.[0]?.message?.content ?? '{}';
      const parsed = JSON.parse(content);

      const action = String(parsed.action ?? '').toLowerCase();
      const known = Object.values(ResponseAction);
      return new LlmDecision(
        known.includes(action) ? action : ResponseAction.SILENT,
        String(parsed.text ?? ''),
        parsed.emotion,
        parsed.continue_listening ?? parsed.should_continue_listening ?? true,
      );
    } finally {
      clearTimeout(timer);
    }
  }
}
