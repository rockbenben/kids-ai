/**
 * AI 供应商目录。
 *
 * 结构参考了 `web-tools-by-ai` 的 provider registry：
 * 每个供应商只描述「事实」（endpoint、默认模型、可选模型），
 * 不掺传输细节。这样换供应商只改配置，不改代码。
 *
 * **密钥只从环境变量读，绝不进客户端**（方案 §45）。
 * 客户端只知道「有个自建 Backend」，不知道背后接的是谁。
 *
 * 绝大多数国产/国际大模型都提供 OpenAI 兼容接口，所以统一走
 * `openai-compat` 一种协议即可覆盖绝大部分场景。
 */

/** 每个供应商：endpoint + 默认模型 + 可选模型。 */
export const PROVIDER_CATALOG = Object.freeze({
  deepseek: {
    label: 'DeepSeek',
    endpoint: 'https://api.deepseek.com/chat/completions',
    defaultModel: 'deepseek-chat',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['deepseek-chat', 'deepseek-reasoner'],
  },
  siliconflow: {
    label: 'SiliconFlow',
    endpoint: 'https://api.siliconflow.cn/v1/chat/completions',
    defaultModel: 'deepseek-ai/DeepSeek-V3',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['deepseek-ai/DeepSeek-V3', 'Qwen/Qwen2.5-7B-Instruct'],
  },
  moonshot: {
    label: 'Moonshot',
    endpoint: 'https://api.moonshot.cn/v1/chat/completions',
    defaultModel: 'moonshot-v1-8k',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['moonshot-v1-8k', 'moonshot-v1-32k'],
  },
  zhipu: {
    label: 'Zhipu GLM',
    endpoint: 'https://open.bigmodel.cn/api/paas/v4/chat/completions',
    defaultModel: 'glm-4-flash',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['glm-4-flash', 'glm-4-plus'],
  },
  qwen: {
    label: 'Qwen (DashScope)',
    endpoint: 'https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions',
    defaultModel: 'qwen-turbo',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['qwen-turbo', 'qwen-plus'],
  },
  openai: {
    label: 'OpenAI',
    endpoint: 'https://api.openai.com/v1/chat/completions',
    defaultModel: 'gpt-4o-mini',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['gpt-4o-mini', 'gpt-4o'],
  },
  groq: {
    label: 'Groq',
    endpoint: 'https://api.groq.com/openai/v1/chat/completions',
    defaultModel: 'llama-3.3-70b-versatile',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['llama-3.3-70b-versatile'],
  },
  openrouter: {
    label: 'OpenRouter',
    endpoint: 'https://openrouter.ai/api/v1/chat/completions',
    defaultModel: 'openai/gpt-4o-mini',
    apiKeyEnv: 'LLM_API_KEY',
    models: ['openai/gpt-4o-mini', 'anthropic/claude-3.5-haiku'],
  },
  /**
   * 自建 / 本地推理（Ollama、LM Studio、vLLM、LiteLLM 等）。
   *
   * 这一类**不需要密钥**，所以 `apiKeyEnv` 缺失时也允许。
   * 对儿童产品来说这是最干净的选项：数据完全不出局域网。
   */
  custom: {
    label: '自定义（OpenAI 兼容）',
    endpoint: null,
    defaultModel: null,
    apiKeyEnv: 'LLM_API_KEY',
    models: [],
    requiresEndpoint: true,
    apiKeyOptional: true,
  },
});

/**
 * 从环境变量解析出实际要用的供应商配置。
 *
 * @returns {{
 *   provider: string, label: string, endpoint: string, model: string,
 *   apiKey: string|undefined, available: boolean, reason?: string,
 * }}
 */
export function resolveLlmProvider(env = process.env) {
  const name = (env.LLM_PROVIDER ?? 'custom').trim().toLowerCase();
  const entry = PROVIDER_CATALOG[name];

  if (!entry) {
    return {
      provider: name,
      label: name,
      endpoint: '',
      model: '',
      apiKey: undefined,
      available: false,
      reason: `未知的 LLM_PROVIDER：「${name}」。可选：${Object.keys(PROVIDER_CATALOG).join(' / ')}`,
    };
  }

  const endpoint = (env.LLM_BASE_URL ?? entry.endpoint ?? '').trim();
  const model = (env.LLM_MODEL ?? entry.defaultModel ?? '').trim();
  const apiKey = (env.LLM_API_KEY ?? '').trim() || undefined;

  if (!endpoint) {
    return {
      provider: name,
      label: entry.label,
      endpoint,
      model,
      apiKey,
      available: false,
      reason: entry.requiresEndpoint
        ? '自定义供应商需要设置 LLM_BASE_URL'
        : '缺少 endpoint',
    };
  }

  if (!model) {
    return {
      provider: name,
      label: entry.label,
      endpoint,
      model,
      apiKey,
      available: false,
      reason: '缺少模型名（LLM_MODEL）',
    };
  }

  if (!apiKey && !entry.apiKeyOptional) {
    return {
      provider: name,
      label: entry.label,
      endpoint,
      model,
      apiKey,
      available: false,
      reason: `缺少 ${entry.apiKeyEnv}（密钥只放在服务端，绝不进客户端）`,
    };
  }

  return { provider: name, label: entry.label, endpoint, model, apiKey, available: true };
}

/**
 * ASR 供应商目录。
 *
 * 它们都提供 OpenAI 兼容的 `POST {base}/audio/transcriptions`，
 * 所以一种实现覆盖全部。
 */
export const ASR_CATALOG = Object.freeze({
  openai: {
    label: 'OpenAI Whisper',
    endpoint: 'https://api.openai.com/v1/audio/transcriptions',
    defaultModel: 'whisper-1',
  },
  siliconflow: {
    label: 'SiliconFlow',
    endpoint: 'https://api.siliconflow.cn/v1/audio/transcriptions',
    defaultModel: 'FunAudioLLM/SenseVoiceSmall',
  },
  groq: {
    label: 'Groq Whisper',
    endpoint: 'https://api.groq.com/openai/v1/audio/transcriptions',
    defaultModel: 'whisper-large-v3-turbo',
  },
  /** 自建 / 本地 Whisper（faster-whisper-server 等），不需要密钥。 */
  custom: {
    label: '自定义（OpenAI 兼容转写）',
    endpoint: null,
    defaultModel: 'whisper-1',
    requiresEndpoint: true,
    apiKeyOptional: true,
  },
});

/**
 * 从环境变量解析 ASR 配置。
 *
 * 未配置时返回 `available: false` 并带上**具体原因** ——
 * 「为什么没做语音识别」必须能直接看到。
 */
export function resolveAsrProvider(env = process.env) {
  const name = (env.ASR_PROVIDER ?? 'custom').trim().toLowerCase();
  const entry = ASR_CATALOG[name];

  if (!entry) {
    return {
      provider: name,
      available: false,
      reason: `未知的 ASR_PROVIDER：「${name}」。可选：${Object.keys(ASR_CATALOG).join(' / ')}`,
    };
  }

  const endpoint = (env.ASR_BASE_URL ?? entry.endpoint ?? '').trim();
  const model = (env.ASR_MODEL ?? entry.defaultModel ?? '').trim();
  const apiKey = (env.ASR_API_KEY ?? env.LLM_API_KEY ?? '').trim() || undefined;

  if (!endpoint) {
    return {
      provider: name,
      label: entry.label,
      available: false,
      reason: entry.requiresEndpoint ? '自定义 ASR 需要设置 ASR_BASE_URL' : '缺少 endpoint',
    };
  }
  if (!apiKey && !entry.apiKeyOptional) {
    return {
      provider: name,
      label: entry.label,
      endpoint,
      model,
      available: false,
      reason: '缺少 ASR_API_KEY（密钥只放在服务端，绝不进客户端）',
    };
  }

  return { provider: name, label: entry.label, endpoint, model, apiKey, available: true };
}

/** 给 /health 用的目录摘要（**不含任何密钥**）。 */
export function catalogSummary() {
  return Object.entries(PROVIDER_CATALOG).map(([id, entry]) => ({
    id,
    label: entry.label,
    endpoint: entry.endpoint,
    defaultModel: entry.defaultModel,
    models: entry.models,
    apiKeyOptional: Boolean(entry.apiKeyOptional),
  }));
}

/** ASR 目录摘要。 */
export function asrCatalogSummary() {
  return Object.entries(ASR_CATALOG).map(([id, entry]) => ({
    id,
    label: entry.label,
    endpoint: entry.endpoint,
    defaultModel: entry.defaultModel,
    apiKeyOptional: Boolean(entry.apiKeyOptional),
  }));
}
