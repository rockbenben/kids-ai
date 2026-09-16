package io.github.rockbenben.kidsai.turn

/**
 * 规则型的语义完整性判断（方案 §22 / §23）。
 *
 * 方案明确要求「不要一开始就用大模型判断」。这一层只回答两个问题：
 * - **明显没说完**（「……然后」「……一个」「……因为」）→ 不完整
 * - **明显说完了**（句末标点、句末语气词、足够长的完整陈述）→ 完整
 * - 其余 → 不确定，交给上层决定
 *
 *   ⚠️ **规范偏离（刻意，尚未做）**：方案 §24 在「不确定」那一支要求
 *   「调用轻量模型 / 后端小模型」，而这里没有 —— 不确定时靠**多等一会儿**
 *   解决（`TurnConfig` 的自适应等待）。理由见 `AppContainer` 里 `turnDetector`
 *   那一段：那一支最常见、又落在关键路径上，每轮多一次模型往返与「要快」冲突。
 *
 * 设计原则是**宁可多等，也不要抢话**（方案 §102）：
 * 判错的代价不对称 —— 多等 1 秒孩子没感觉，抢一次话孩子就失去兴趣了。
 * 所以「未完成」的规则刻意做得比较宽，而「完整」的规则做得比较严。
 */
class RuleBasedSemanticCompletionDetector : SemanticCompletionDetector {

    override suspend fun isComplete(text: String): CompletionResult {
        val normalized = text.trim()

        if (normalized.isEmpty()) {
            return CompletionResult(
                complete = false,
                confidence = EMPTY_TEXT_CONFIDENCE,
                reason = "没有识别到文本",
            )
        }

        val lastChar = normalized.last()

        // 0. 整体就是一个完整的短回应 → 直接判定完整。
        //    必须先于「以某个词结尾」的规则，否则「现在」（以介词「在」结尾）
        //    和「要」（以助动词「要」结尾）会被误判成没说完。
        if (normalized in STANDALONE_COMPLETE_PHRASES) {
            return complete("本身就是一句完整的短回应", STANDALONE_CONFIDENCE)
        }

        // 1. 省略号 / 拖长音 → 明显没说完。
        //    「然后……」「嗯……」都是孩子在思考，不是说完了（方案 §98 明确要求）。
        //    必须在句末标点判断**之前**，否则「……」会被当成完整句子。
        if (endsWithTrailingOff(normalized)) {
            return incomplete("以省略号结尾，话还没说完", TRAILING_OFF_CONFIDENCE)
        }

        // 2. 句末标点 → 明确完整
        if (lastChar in SENTENCE_END_PUNCTUATION) {
            return complete("以句末标点「$lastChar」结尾", SENTENCE_END_CONFIDENCE)
        }

        // 3. 逗号 / 顿号 / 分号结尾 → 明确未完成（还有下半句）
        if (lastChar in TRAILING_COMMA) {
            return incomplete("以「$lastChar」结尾，后面还有内容", COMMA_CONFIDENCE)
        }


        // 4. 数量词短语结尾 → 后面还缺一个名词。
        //    这就是方案 §102 的核心场景：「爸爸今天给我买了一个」
        endsWithQuantifierPhrase(normalized)?.let { phrase ->
            return incomplete("以数量词「$phrase」结尾，后面还应该有名词", QUANTIFIER_CONFIDENCE)
        }

        // 5. 连词 / 副词结尾 → 后面明显还有内容
        findTail(normalized, INCOMPLETE_CONNECTIVES)?.let { word ->
            return incomplete("以「$word」结尾，明显还没说完", CONNECTIVE_CONFIDENCE)
        }

        // 6. 介词 / 及物动词 / 助动词结尾 → 后面还缺宾语
        findTail(normalized, INCOMPLETE_TAILS)?.let { word ->
            return incomplete("以「$word」结尾，后面还缺内容", TAIL_WORD_CONFIDENCE)
        }

        // 7. 疑问词结尾 → 问完了。
        //
        // ⚠️ 必须排在语气词**之前**：`吗` / `吧` / `嘛` 两边都有，
        // 而疑问的置信度更高（0.88 vs 0.80），落在语气词那一支会把
        // 「明显完整」降级成「一般完整」—— 那样 [TurnConfig.earlyEndSilenceMs]
        // 的提前结束就不会生效，而它正是为「问你」这种场景准备的。
        //
        // 这一条对本机识别（Vosk）尤其重要：**它不给标点**，
        // 所以「恐龙是什么」不会以「？」结尾，靠标点那条规则永远命中不了。
        findTail(normalized, QUESTION_TAILS)?.let { word ->
            // ⚠️ 多字疑问词前面必须**有内容**。
            //
            // 不要求的话，「为什么」「什么」这种**只在句首用**的词会被当成问完了 ——
            // 而它们单独出现时恰恰是**没说完**（孩子在组织后半句），
            // 于是 AI 在他刚要接着说的时候抢话。
            //
            // 单字（吗 / 吧 / 嘛）不需要这个条件：「好吗」「是吗」本身就是完整的问题。
            val hasContentBefore = word.length == 1 || normalized.length > word.length + 1
            if (hasContentBefore) {
                return complete("以疑问词「$word」结尾，问完了", QUESTION_CONFIDENCE)
            }
        }

        // 8. 句末语气词 → 倾向于说完了
        findTail(normalized, COMPLETE_PARTICLES)?.let { word ->
            return complete("以句末语气词「$word」结尾", PARTICLE_CONFIDENCE)
        }

        // 9. **相当长**而且没有任何未完成信号 → 倾向于是一个完整的陈述。
        //    ASR 结果经常没有标点，所以不能只靠标点判断。
        //
        // ⚠️ 这个门槛原来是 6 个字，而真机反馈证明它太松了：
        // 孩子说「我今天在幼儿园」（7 个字）停下来想词，就会被判成「说完了」
        // → AI 在他刚要接着说的时候抢话。
        //
        // 6 个字在中文里只有两三个词，**远远不够**说明一个句子说完了；
        // 而孩子的话本来就不长。所以门槛提到 10 个字 ——
        // 到了这个长度，「停下来想词」的概率明显低于「说完了」。
        //
        // 落在这条以下的（6~9 个字、又没有任何线索）会走到第 9 条「拿不准」，
        // 由上层**多等一点**再决定（见 TurnConfig.uncertainExtraWaitMs）——
        // 而不是立刻接话。
        if (normalized.length >= LONG_TEXT_LENGTH) {
            return complete("长度足够且没有未完成信号", LONG_TEXT_CONFIDENCE)
        }

        // 9. 其余情况：规则拿不准。
        //    注意 confidence 很低，上层不会因此让孩子多等（见 TurnConfig）。
        return CompletionResult(
            complete = false,
            confidence = UNCERTAIN_CONFIDENCE,
            reason = "规则无法确定",
        )
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun complete(reason: String, confidence: Float) =
        CompletionResult(complete = true, confidence = confidence, reason = reason)

    private fun incomplete(reason: String, confidence: Float) =
        CompletionResult(complete = false, confidence = confidence, reason = reason)

    /** 在词表里找出现在文本末尾的那个词（优先匹配更长的）。 */
    private fun findTail(text: String, words: List<String>): String? =
        words.firstOrNull { text.endsWith(it) }

    /**
     * 文本末尾是不是「拖长音 / 省略号」。
     *
     * 「然后……」「嗯……」这类表达的意思是「我还在想」，
     * 而不是「我说完了」（方案 §98 明确要求这两种情况都判 WAIT）。
     */
    private fun endsWithTrailingOff(text: String): Boolean =
        TRAILING_OFF_MARKS.any { text.endsWith(it) }


    /**
     * 文本末尾是不是「数词 + 量词」。
     *
     * 只收录**需要名词**的物量词（个 / 只 / 本 / 辆 …），
     * 刻意排除「岁 / 年 / 次 / 点」这类本身就能结束句子的词 ——
     * 否则「我五岁」会被误判成没说完。
     */
    private fun endsWithQuantifierPhrase(text: String): String? {
        if (text.length < 2) return null
        val numeral = text[text.length - 2]
        val classifier = text.last()
        if (numeral !in NUMERAL_CHARS) return null
        if (classifier !in OBJECT_CLASSIFIERS) return null
        return "$numeral$classifier"
    }

    companion object {
        // --- 置信度 ---

        private const val SENTENCE_END_CONFIDENCE = 0.95f
        private const val COMMA_CONFIDENCE = 0.90f
        private const val QUANTIFIER_CONFIDENCE = 0.90f
        private const val CONNECTIVE_CONFIDENCE = 0.85f
        private const val TRAILING_OFF_CONFIDENCE = 0.88f
        private const val TAIL_WORD_CONFIDENCE = 0.75f
        private const val PARTICLE_CONFIDENCE = 0.80f

        /** 疑问词结尾。比语气词高 —— 见 `QUESTION_TAILS` 的说明。 */
        private const val QUESTION_CONFIDENCE = 0.88f
        private const val STANDALONE_CONFIDENCE = 0.85f
        private const val LONG_TEXT_CONFIDENCE = 0.60f
        private const val UNCERTAIN_CONFIDENCE = 0.40f
        private const val EMPTY_TEXT_CONFIDENCE = 0.30f

        /**
         * 「相当长」的门槛（第 8 条规则）：超过这个长度、且没有未完成信号，
         * 就认为是一句完整的陈述。
         *
         * ⚠️ 原来是 6 —— 而 6 个中文字只有两三个词，孩子说「我今天在幼儿园」
         * 停下来想词就会被误判成「说完了」。真机反馈证明这个门槛太松。
         * 提到 10 之后，6~9 个字又没有线索的情况会落到「拿不准」，
         * 由上层多等一点再决定（见 `TurnConfig.uncertainExtraWaitMs`）。
         */
        private const val LONG_TEXT_LENGTH = 10

        /**
         * 本身就是完整回应的短语。
         *
         * 这些词整体就是一句完整的回答，但它们**恰好以**某个「未完成信号词」结尾
         * （「现在」以「在」结尾、「要」以「要」结尾），
         * 所以必须在词尾规则之前先匹配掉，否则会被误判成没说完。
         */
        private val STANDALONE_COMPLETE_PHRASES = setOf(
            "好", "好的", "好啊", "好吧", "行", "可以", "不可以", "不行",
            "嗯", "嗯嗯", "对", "对的", "是", "是的", "不是", "没有", "有",
            "要", "不要", "想", "不想", "会", "不会", "知道", "不知道",
            "谢谢", "谢谢你", "再见", "你好", "现在", "马上", "等一下",
            "好了", "完了", "对了", "没关系", "差不多", "对不起", "够了", "不要了",

            // 下面这一组是拿儿童语句做语料回归时补上的。
            //
            // 它们都以「要 / 去 / 知道 / 想 / 会 / 喜欢 / 有」这类
            // 及物动词或助动词结尾，会被第 6 条「后面还缺宾语」判成没说完 ——
            // 但孩子说完就真的说完了，后面并没有宾语。
            //
            // 代价是实打实的：孩子说「我不要」，AI 白等 2.2 秒
            //（基础等待 1.8s 撑到兜底 4s）才回一句「嗯嗯」。
            //
            // 为什么用显式词表而不是「短句 + 否定词」这类启发式：
            // 试过那个写法，「我知道」不以否定词开头，照样漏；
            // 而放宽条件又会让「我不喜欢…（停顿）…吃青菜」被抢话。
            // 显式列举不会误伤别的输入，新发现的句子往这里加即可。
            // 判据是「本身就是一个完整的谓语」：
            //   · 否定式：我不要 / 我不去 / 我没有 —— 否定词让谓语自足
            //   · 带宾语：我不要这个
            //   · 状态式：我知道
            //   · 祈使句：别动
            //
            // 反面例子（**不能**加进来）：我要 / 我想 / 我会 / 给我 ——
            // 它们明显还缺一个宾语，加进来会让「我要…那个玩具」被抢话。
            "我不要", "我不去", "我不想", "我不会", "我不喜欢",
            "我没有", "我不是", "我不吃", "我不玩", "我不要这个",
            "我知道", "别动", "别碰",
        )

        /** 句末标点。**刻意不含省略号** —— 省略号表示「还在想」，见 [TRAILING_OFF_MARKS]。 */
        private val SENTENCE_END_PUNCTUATION = setOf(
            '。', '！', '？', '!', '?', '.', '～', '~',
        )

        /**
         * 拖长音 / 省略号。
         *
         * 必须放在句末标点判断**之前**：`"..."` 也以 `.` 结尾，
         * `"……"` 也以 `…` 结尾，顺序反了就会把「还在想」误判成「说完了」。
         */
        private val TRAILING_OFF_MARKS = listOf(
            "……", "…", "...", "。。。", "。。", "~~", "～～",
        )

        /** 出现在句尾说明「后面还有」的标点。 */
        private val TRAILING_COMMA = setOf('，', ',', '、', '；', ';', '：', ':')

        /** 数词。 */
        private val NUMERAL_CHARS = "一二两三四五六七八九十半几".toSet()

        /**
         * 需要名词的物量词。
         *
         * 刻意不含「岁 / 年 / 月 / 日 / 天 / 次 / 遍 / 下 / 点 / 层 / 间 / 段 / 场」——
         * 这些本身就能结束一个句子。
         */
        private val OBJECT_CLASSIFIERS = "个只件辆本条块根张双杯碗位名台部首句朵颗把座匹棵支面盏瓶盒包袋串束副套份篇门".toSet()

        /** 连词 / 副词：出现在句尾说明话没说完。 */
        private val INCOMPLETE_CONNECTIVES = listOf(
            "然后", "后来", "接着", "之后", "就是", "那个", "这个", "因为", "所以",
            "可是", "但是", "不过", "还有", "而且", "比如说", "比如", "如果", "要是",
            "虽然", "不然", "否则", "反正", "结果", "于是", "以及", "或者", "还是",
            "本来", "原来", "其实", "终于",
        )

        /** 介词 / 及物动词 / 助动词：出现在句尾说明还缺宾语。 */
        private val INCOMPLETE_TAILS = listOf(
            "和", "跟", "与", "把", "被", "给", "从", "向", "对", "为", "在", "到",
            "是", "有", "想", "要", "会", "能", "觉得", "喜欢", "知道", "告诉",
            "看见", "听到", "说", "看", "听", "去", "来", "问", "教", "带", "帮",
        )

        /** 句末语气词：出现在句尾说明说完了。 */
        private val COMPLETE_PARTICLES = listOf(
            "了", "啦", "吧", "呢", "吗", "呀", "啊", "哦", "嘛", "呗", "咯", "哟", "哈",
        )

        /**
         * 疑问词结尾 → 问完了。
         *
         * ## 为什么单独一条
         *
         * 真机反馈：「感觉每次问你都要等」。而「问你」正是**最该快**的场景 ——
         * 孩子问完了，答案就该来。方案 §57 的目标是
         * 「儿童说完 → AI 开始发声 < 2 秒」。
         *
         * ## 为什么不能靠句末标点
         *
         * 本机识别（Vosk）**不给标点**，所以「恐龙是什么」永远不会以「？」结尾。
         * 而目录里默认就是本机识别 —— 也就是说标点那条规则在默认配置下
         * 几乎从不生效。
         *
         * ## 为什么只放「结尾」
         *
         * 用 `findTail`（判断结尾）而不是 `contains`：
         * 「我知道什么……」里也有「什么」，但那是没说完。
         * 结尾是疑问词，才说明这句话问完了。
         *
         * ⚠️ 刻意**没有**放「呢」：它经常出现在句子中间（「我今天呢……」）。
         * 也没有放「怎么」：「怎么做」以「做」结尾，而「怎么」单独出现是没说完 ——
         * 它和「为什么」一样只在句首用。
         */
        private val QUESTION_TAILS = listOf(
            "什么", "哪里", "哪儿", "哪个", "谁的", "谁", "多少", "几点", "吗", "吧", "嘛",
        )
    }
}
