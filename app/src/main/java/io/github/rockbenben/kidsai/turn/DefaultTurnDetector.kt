package io.github.rockbenben.kidsai.turn

/**
 * [TurnDetector] 的默认实现（方案 §21 / §24）。
 *
 * 判定流程（数字全部来自 [TurnConfig]，**刻意不抄在这里**）：
 * ```text
 * 静音时长
 *   │
 *   ├─ < shortSilenceMs ──────────────────── WAIT          孩子换气 / 想词
 *   │
 *   ├─ shortSilenceMs ~ baseSilenceTimeoutMs  POSSIBLE_END  「我在等你继续说……」
 *   │
 *   └─ ≥ baseSilenceTimeoutMs ─┬─ 语义明显完整 ────── END
 *                              ├─ 语义明显未完成 ──── WAIT（最多等到 maxContinuationWaitMs）
 *                              └─ 规则拿不准 ──────── WAIT（再等到 base + uncertainExtraWaitMs）→ END
 * ```
 * 另外还有两支「**还没拿到最终识别结果**」的等待，见 [onSilence] 里那两处说明 ——
 * 它们不在这张图上，但同样是「不能结束这一轮」的理由。
 *
 * ⚠️ 这一段原来写死了「700ms / 1800ms / 4000ms / 2200ms」，而四个默认值后来都改过。
 * **凡是手抄进注释的数字都会腐烂** —— 要改就直接改 [TurnConfig] 的字段。
 *
 * 三个刻意的设计：
 *
 * 1. **等待时长会自适应**（方案 §20）。如果孩子刚才在句子中间停顿了 900ms 又接着说，
 *    说明 900ms 对他来说很正常，那这次的等待时间就相应延长。说话慢的孩子不会被催。
 *
 * 2. **判错的代价是不对称的**。多等一会儿孩子没感觉，抢一次话孩子就不想说了。
 *    所以「拿不准」时偏向**等**（见 [TurnConfig.uncertainExtraWaitMs]，
 *    那一支曾经是反的，真机反馈证明反着做会抢话）。
 *
 *    ⚠️ 曾经还想加一支「**明显完整**时提前结束」（在 [TurnConfig.baseSilenceTimeoutMs]
 *    之前就 END），让「恐龙是什么」这种问句快一点。**已经撤掉了** ——
 *    它必须保证 `endUtterance()` 已经调用、最终识别结果已经回来，
 *    否则 AI 会拿着半截 partial 回答（表现为「答非所问」）。
 *    那个约束和 `postRollMs` 耦合，而测试脚手架里的假 ASR
 *    在 `endUtterance` 之前就会吐出 final，**模拟不出这个顺序** ——
 *    与其留一支测不到的时序，不如不做。
 *    真正把「问一句」变快的是另外两件事：等待起点改成「孩子最后一个字」
 *    （见 `ConversationEngineImpl.silenceStartedAtMs`），
 *    以及 [RuleBasedSemanticCompletionDetector] 的疑问词规则。
 *
 * 3. **「拿不准」的额外等待不叠加在自适应等待上** —— 那是同一件事，收两次费。
 */
class DefaultTurnDetector(
    config: TurnConfig = TurnConfig(),
    private val completionDetector: SemanticCompletionDetector =
        RuleBasedSemanticCompletionDetector(),
) : TurnDetector {

    /**
     * 当前生效的配置。
     *
     * 是 `var` 而不是 `val`：用户在设置里改「孩子说完之后等多久」之后，
     * 必须能在下一次会话开始时生效（方案 §71）。
     * 访问由引擎侧的 turnMutex 串行化。
     */
    @Volatile
    private var config: TurnConfig = config

    override fun configure(config: TurnConfig) {
        this.config = config
    }

    /**
     * 这个 turn 里**已经定稿**的段落。
     *
     * 一个 turn 可能跨多个 VAD 分段：孩子说一半、停一下、再接着说。
     * 每段结束都会来一个 ASR final，它们必须**拼起来**。
     */
    private var committedText: String = ""

    /** 当前这一段的 partial。同一段里更完整的结果会替换它。 */
    private var currentSegmentText: String = ""

    private var speechObserved: Boolean = false

    /**
     * 现在手里的文本是不是**最终结果**（`onFinalText` 给的）。
     *
     * `onPartialText` 给的是中途结果。云端识别时两者之间隔着一次网络往返 ——
     * 而回合等待只有 [TurnConfig.baseSilenceTimeoutMs]（800ms），
     * **最终结果很可能还没回来，回合就该结束了**。
     *
     * 不等的话 AI 会拿着半截 partial 去回答（答非所问），或者什么都没拿到
     * （不理我）—— 而日志里每一段识别都是对的，很难查。
     */
    private var textIsFinal: Boolean = false

    private var lastSilenceMs: Long = 0L

    /**
     * 孩子在句子中间最长的一次停顿。
     *
     * **跨轮保留**：它描述的是这个孩子的说话节奏，不是一个 turn 的属性。
     */
    private var continuationPauseMs: Long = 0L

    /**
     * 这一轮到目前为止，孩子说了的全部内容。
     *
     * ⚠️ 曾经这里直接返回一个 `text` 字段，而 `onFinalText` 是**赋值**不是追加 ——
     * 于是「我今天」+ 停顿 +「去学校了。」之后，turn 结束时只剩「去学校了。」，
     * 前半句**静默丢失**。AI 拿着半句话回答，表现是「答非所问」，
     * 而两端日志都看不出问题（每一段识别都是对的）。
     *
     * 单段语音时完全正常，所以只有「孩子中途停顿过」这一条路会踩到 ——
     * 而那恰恰是这个产品最核心的场景（方案 §2.1 / §102）。
     */
    override val currentText: String get() = committedText + currentSegmentText

    override val longestContinuationPauseMs: Long get() = continuationPauseMs

    override fun onSpeechStarted() {
        // ⚠️ 顺序很重要：必须**先**把刚刚结束的那段停顿记下来，再清空计时。
        // 反过来的话，孩子「停顿 1 秒 → 又接着说」这个节奏信息就丢了，
        // 自适应等待也就永远不会生效。
        noteChildContinued()

        speechObserved = true
        // 刻意不清空已定稿的文本：ASR 的 partial 可能还没到，
        // 而且一句话中间重新开口属于同一个 turn。
    }

    override fun onPartialText(text: String) {
        if (text.isBlank()) return
        noteChildContinued()
        // 只替换**当前这一段**的中间结果，前面几段已经定稿的不能动
        currentSegmentText = text
        // 文本又变了 → 它不再是最终结果。
        textIsFinal = false
    }

    override fun onFinalText(text: String) {
        if (text.isBlank()) return
        noteChildContinued()
        committedText = joinSegments(committedText, text)
        currentSegmentText = ""
        textIsFinal = true
    }

    override suspend fun onSilence(durationMs: Long): TurnEvaluation {
        lastSilenceMs = durationMs

        if (!speechObserved) {
            return evaluate(TurnDecision.WAIT, TurnReason.NO_SPEECH_YET, durationMs)
        }

        val timeoutMs = effectiveTimeoutMs()

        // 1. 静音太短：孩子正常换气 / 想词，什么都不做（方案 §21）
        if (durationMs < config.shortSilenceMs) {
            return evaluate(TurnDecision.WAIT, TurnReason.SHORT_SILENCE, durationMs, timeoutMs)
        }

        // 2. 完全没有识别到文本：不能立刻结束这一轮。
        //    这种情况很可能是咳嗽 / 笑声 / 碰撞 / 电视声（方案 §16），
        //    也可能是 ASR 还没出结果 —— 两者都没有什么可回应的。
        //    方案 §98 明确要求「咳嗽/笑声/噪音 => 不应触发 END」。
        //    但仍然受兜底上限约束，避免永远卡在等待里。
        if (currentText.isBlank()) {
            if (durationMs >= config.maxContinuationWaitMs) {
                // 结束的原因是「等太久了」而不是「没文本」，所以用兜底的 reason。
                return evaluate(
                    TurnDecision.END,
                    TurnReason.MAX_WAIT_EXCEEDED,
                    durationMs,
                    timeoutMs,
                )
            }
            return evaluate(TurnDecision.WAIT, TurnReason.NO_TEXT, durationMs, timeoutMs)
        }

        // 3.5 ★ 还在等**最终**识别结果 → 不能结束。
        //
        // 这一支是 2026-09-18 把回合等待从 1800 缩到 800 之后**必须**有的：
        // 云端识别的 final 要等一次网络往返（约 300~800ms），
        // 而 VAD 的滞回窗口已经占掉 700ms ——
        // 不等的话，回合会在最终结果回来之前就结束，AI 拿着**半截 partial** 去回答。
        //
        // 上限是 [TurnConfig.waitingFinalAsrMaxMs]（1500ms，从孩子最后一个字算起）：
        // 识别服务挂了也不能永远等，到点按「没文本」处理，
        // 由「说了话却没识别出内容」那条告警告诉用户。
        if (!textIsFinal) {
            if (durationMs >= config.waitingFinalAsrMaxMs) {
                return evaluate(
                    TurnDecision.END,
                    TurnReason.MAX_WAIT_EXCEEDED,
                    durationMs,
                    timeoutMs,
                )
            }
            return evaluate(TurnDecision.WAIT, TurnReason.WAITING_FINAL_ASR, durationMs, timeoutMs)
        }

        // 4. 还没到结合语义判断的时刻：进入「可能结束」
        if (durationMs < timeoutMs) {
            return evaluate(
                TurnDecision.POSSIBLE_END,
                TurnReason.POSSIBLE_END_WAITING,
                durationMs,
                timeoutMs,
            )
        }

        val completion = completionDetector.isComplete(currentText)

        // 5. 兜底：等太久了，按「说完了」处理，避免 AI 永远沉默（方案 §66）
        if (durationMs >= config.maxContinuationWaitMs) {
            return evaluate(
                TurnDecision.END,
                TurnReason.MAX_WAIT_EXCEEDED,
                durationMs,
                timeoutMs,
                completion,
            )
        }

        // 6. 语义明显完整 → 结束
        if (completion.complete) {
            return evaluate(
                TurnDecision.END,
                TurnReason.SEMANTIC_COMPLETE,
                durationMs,
                timeoutMs,
                completion,
            )
        }

        // 7. 有把握地认为没说完 → 继续等
        //    这就是方案 §102 的核心场景：「爸爸今天给我买了一个」+ 停顿 2 秒，不能回复。
        if (completion.confidence >= config.incompleteConfidenceThreshold) {
            return evaluate(
                TurnDecision.WAIT,
                TurnReason.SEMANTIC_INCOMPLETE,
                durationMs,
                timeoutMs,
                completion,
            )
        }

        // 8. 规则也拿不准 → **再多等一点**，然后才按「说完了」处理。
        //
        // ⚠️ 这里原来直接 END（「不让孩子干等」）—— 而真机反馈证明那个取舍是错的：
        // 孩子说「我今天在幼儿园」停下来想词（约 2 秒），规则因为「够长了」
        // 判成完整 → AI 在他刚要接着说的时候抢话。
        //
        // 本类的注释自己写着「抢一次话孩子就不想说了」，所以拿不准时应当
        // **偏向等**。但也不能一直等（本机识别不给标点，那会让每句话都慢两秒多）。
        //
        // ## ⚠️ 不要再把它**叠加**在自适应等待上
        //
        // 第一版写的是 `durationMs < timeoutMs + uncertainExtraWaitMs`，
        // 而 `timeoutMs` 里已经含了「孩子这一轮中途停顿过多久」——
        // 于是同一个顾虑被补偿了两次：
        // ```text
        // 孩子中途停过 1 秒 → 自适应 1800 + 1000 = 2800
        //                   → 再 + 900 = 3700     ← 凭空多等近一秒
        // ```
        // 真机反馈：「感觉每次问你都要等」。所以改成取**较大者**，
        // 并且当自适应已经因为「孩子爱停顿」而延长时，**完全跳过**这笔额外等待 ——
        // 那正是它本来要补偿的东西。
        //
        // Phase 5 会在这里插入一次轻量模型判断（方案 §23），把不确定区间收窄。
        val uncertainDeadline = if (continuationPauseMs > 0) {
            // 孩子这一轮已经中途停顿过：自适应等待已经在补偿，不要再叠加。
            timeoutMs
        } else {
            maxOf(timeoutMs, config.baseSilenceTimeoutMs + config.uncertainExtraWaitMs)
        }
        if (durationMs < uncertainDeadline) {
            return evaluate(
                TurnDecision.WAIT,
                TurnReason.SEMANTIC_UNCERTAIN,
                durationMs,
                timeoutMs,
                completion,
            )
        }

        return evaluate(
            TurnDecision.END,
            TurnReason.SEMANTIC_UNCERTAIN,
            durationMs,
            timeoutMs,
            completion,
        )
    }

    override fun reset() {
        committedText = ""
        currentSegmentText = ""
        speechObserved = false
        lastSilenceMs = 0L
        textIsFinal = false
        // continuationPauseMs 刻意不清空，见字段注释。
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    /**
     * 把一段新的识别结果接到已经定稿的文本后面。
     *
     * 直接拼接对中文是对的（ASR 的 final 自带标点，中间再加空格反而错）。
     * 但英文会粘成一个词：`"I went" + "to school"` → `"I wentto school"`。
     * 所以只在**两侧都是 ASCII 字母数字**时补一个空格 ——
     * 中文、标点、以及「英文接中文」都走直接拼接。
     */
    private fun joinSegments(committed: String, next: String): String {
        if (committed.isEmpty()) return next
        val boundaryNeedsSpace =
            committed.last().isAsciiWordChar() && next.first().isAsciiWordChar()
        return if (boundaryNeedsSpace) "$committed $next" else committed + next
    }

    private fun Char.isAsciiWordChar(): Boolean = code < 128 && isLetterOrDigit()

    /**
     * 孩子又说话了。
     *
     * 如果上一次判定时已经存在一段明显静音，说明那段停顿对他来说是正常的，
     * 记下来用于延长后续的等待时间（方案 §20）。
     */
    private fun noteChildContinued() {
        if (lastSilenceMs >= config.shortSilenceMs) {
            continuationPauseMs = maxOf(continuationPauseMs, lastSilenceMs)
        }
        lastSilenceMs = 0L
    }

    private fun effectiveTimeoutMs(): Long =
        config.effectiveSilenceTimeoutMs(continuationPauseMs)

    private fun evaluate(
        decision: TurnDecision,
        reason: TurnReason,
        silenceMs: Long,
        effectiveTimeoutMs: Long = effectiveTimeoutMs(),
        completion: CompletionResult? = null,
    ) = TurnEvaluation(
        decision = decision,
        reason = reason,
        silenceMs = silenceMs,
        effectiveTimeoutMs = effectiveTimeoutMs,
        completion = completion,
    )
}
