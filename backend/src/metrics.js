/**
 * 会话指标聚合（方案 §58 / §59）。
 *
 * 方案 §58 把 `false_turn_end_rate` 称为「比普通 ASR accuracy 更重要」的指标。
 * 但这个指标只有在**很多场会话**上才有意义 —— 单场的数字全是噪声。
 * 这个文件就是把它攒起来的地方。
 *
 * 两条设计原则：
 *
 * 1. **只认数字，不认别的。** [ingest] 只读取白名单里的数值字段，
 *    多余字段一律忽略。这是刻意的：指标上报是最容易顺手塞进用户内容的地方，
 *    与其靠代码评审守住，不如让类型层面根本存不下（方案 §55 / §56）。
 *
 * 2. **留最近的样本算分位数，而不是只留平均。** §57 的延迟目标看的是尾部
 *    （「大部分时候很快」不等于体验好），只报平均值会把问题盖住。
 *    样本量有上限，不会无限涨（方案 §106：不要复杂数据库）。
 */

/** 只接受这些字段，其余一律忽略。 */
const NUMERIC_FIELDS = Object.freeze([
  'durationMs',
  'turns',
  'vadFrames',
  'bargeInCount',
  'lastBargeInLatencyMs',
  'bargeInBudgetMs',
  'lastSpeechToResponseMs',
  'responseLatencySamples',
  'spokenTurns',
  'interruptedTurns',
  'falseTurnEndRate',
]);

const MAX_SAMPLES = 2000;

export class MetricsAggregator {
  constructor(options = {}) {
    this.maxSamples = options.maxSamples ?? MAX_SAMPLES;
    this.reset();
  }

  reset() {
    this.sessions = 0;
    this.turns = 0;
    this.vadFrames = 0;

    this.bargeInCount = 0;
    this.bargeInWithinBudget = 0;
    /**
     * 上报里**没带预算**、因而判不了「是否超预算」的次数。
     *
     * 见 [ingest] 里那段说明：判不了的那些不能混进 `withinBudgetRate` 的分子，
     * 也不能假装它们「超了预算」。单独计数，让看板能区分
     * 「打断变慢了」和「客户端没报预算」。
     */
    this.bargeInBudgetUnknown = 0;
    this.spokenTurns = 0;
    this.interruptedTurns = 0;

    this.speechToResponseSamples = [];
    this.bargeInLatencySamples = [];

    /** 被丢弃的字段名，用于确认「真的有东西被挡住了」。 */
    this.rejectedFields = new Set();
  }

  /**
   * 收下一份上报。
   *
   * @param {object} report 只读取 [NUMERIC_FIELDS] 里出现的字段
   * @returns {boolean} 是否是有效上报
   */
  ingest(report) {
    if (!report || typeof report !== 'object') return false;

    // 白名单：不在名单里的字段连读都不读，直接记下来
    for (const key of Object.keys(report)) {
      if (!NUMERIC_FIELDS.includes(key) && key !== 'sessionId') {
        this.rejectedFields.add(key);
      }
    }

    const value = (key) => {
      const raw = report[key];
      const number = Number(raw);
      return Number.isFinite(number) && number >= 0 ? number : 0;
    };

    const turns = value('turns');
    const bargeInCount = value('bargeInCount');
    const spokenTurns = value('spokenTurns');

    // 完全空的一场会话不该进统计 —— 它只会把平均值拉得好看
    if (turns === 0 && bargeInCount === 0 && spokenTurns === 0) return false;

    this.sessions += 1;
    this.turns += turns;
    this.vadFrames += value('vadFrames');
    this.bargeInCount += bargeInCount;
    this.spokenTurns += spokenTurns;
    this.interruptedTurns += value('interruptedTurns');

    // ⚠️ 这里原来写的是 `value('bargeInBudgetMs') || 300` —— 一个**过期的默认值**。
    //
    // 300 是方案 §63 的要求，而客户端早已按真机反馈把它改过两次
    // （见客户端的 `ConversationConfig.DEFAULT_INTERRUPT_BUDGET_MS`），
    // 而且客户端**每次上报都带上这个字段**。所以 `|| 300` 只在
    // 「上报里没有这个字段」时生效 —— 而那种情况下 300 是一个**编出来的数**：
    // 用它算出来的 `withinBudget` 会把正常的打断记成超预算，
    // 于是看板上出现一个**假的告警**，而没人能从数字上看出来它是编的。
    //
    // 同一个坑客户端那边已经踩过一次（`ConversationMetrics` 里也写着 300，
    // 改成 700 之后那边还停在 300），修法是**删掉重复的那个数字**。
    // 后端跨语言拿不到客户端常量，所以这里改成**不编**：
    // 客户端没说预算就不判，并且单独计数。
    const budget = value('bargeInBudgetMs');
    const bargeInLatency = value('lastBargeInLatencyMs');
    if (bargeInCount > 0) {
      if (budget > 0) {
        if (bargeInLatency <= budget) {
          this.bargeInWithinBudget += 1;
        }
      } else {
        this.bargeInBudgetUnknown += 1;
      }
      push(this.bargeInLatencySamples, bargeInLatency, this.maxSamples);
    }

    const responseLatency = value('lastSpeechToResponseMs');
    if (value('responseLatencySamples') > 0 && responseLatency > 0) {
      push(this.speechToResponseSamples, responseLatency, this.maxSamples);
    }

    return true;
  }

  summary() {
    return {
      sessions: this.sessions,
      turns: this.turns,
      vadFrames: this.vadFrames,

      bargeIn: {
        count: this.bargeInCount,
        withinBudget: this.bargeInWithinBudget,
        /**
         * 上报里没带预算、判不了的次数。**正常情况下应该是 0** ——
         * 客户端每次上报都带 `bargeInBudgetMs`（见 `MessageProtocol.metricsReport`）。
         * 非 0 说明对面是老版本客户端，或者上报被谁裁过字段。
         */
        budgetUnknown: this.bargeInBudgetUnknown,
        /**
         * 打断落在预算内的比例。
         *
         * ⚠️ 预算**由客户端给**（`bargeInBudgetMs`），这里不假设任何数字 ——
         * 见 [ingest] 里那段说明。所以这个比例只统计「知道预算」的那些上报，
         * 判不了的记在 [budgetUnknown] 里。
         */
        withinBudgetRate: ratio(this.bargeInWithinBudget, this.bargeInCount),
        latencyMs: describe(this.bargeInLatencySamples),
      },

      speechToResponse: {
        /** 方案 §57 的目标是 < 2000ms。 */
        latencyMs: describe(this.speechToResponseSamples),
      },

      falseTurnEnd: {
        spokenTurns: this.spokenTurns,
        interruptedTurns: this.interruptedTurns,
        /** 方案 §58 的核心指标。 */
        rate: ratio(this.interruptedTurns, this.spokenTurns),
      },

      /**
       * 被忽略的字段。正常情况下应该是空的 ——
       * 一旦这里出现东西，说明客户端往上报里加了白名单之外的内容，
       * 那多半意味着有人想把用户数据带出来（方案 §55 / §56）。
       */
      rejectedFields: [...this.rejectedFields],
    };
  }
}

function push(list, value, max) {
  list.push(value);
  if (list.length > max) list.splice(0, list.length - max);
}

function ratio(numerator, denominator) {
  if (!denominator) return 0;
  return Number((numerator / denominator).toFixed(4));
}

/** 平均 + 分位数。只看平均值会把尾部延迟盖住。 */
function describe(samples) {
  if (samples.length === 0) {
    return { samples: 0, avg: 0, p50: 0, p95: 0, max: 0 };
  }
  const sorted = [...samples].sort((a, b) => a - b);
  const sum = sorted.reduce((acc, v) => acc + v, 0);

  return {
    samples: sorted.length,
    avg: Math.round(sum / sorted.length),
    p50: percentile(sorted, 0.5),
    p95: percentile(sorted, 0.95),
    max: sorted[sorted.length - 1],
  };
}

function percentile(sorted, p) {
  if (sorted.length === 0) return 0;
  const index = Math.min(sorted.length - 1, Math.floor(sorted.length * p));
  return sorted[index];
}
